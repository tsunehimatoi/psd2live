package io.github.psd2live.core.mesh

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.core.RasterMeshCoverage
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshFillAlgorithm
import io.github.psd2live.document.MeshFillParameters
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.document.PoissonFillParameters
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Acceptance checks for ArtMesh Structural PSLG Specification v1.0. */
class PslgStructureSpecTest {
	private fun smoothstep(edge0: Double, edge1: Double, x: Double): Double {
		val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
		return t * t * (3 - 2 * t)
	}

	private fun mix(a: Double, b: Double, t: Double) = a + (b - a) * t

	private fun put(rgba: ByteArray, width: Int, x: Int, y: Int, r: Double, g: Double, b: Double, a: Double) {
		val i = (y * width + x) * 4
		rgba[i] = (r.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
		rgba[i + 1] = (g.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
		rgba[i + 2] = (b.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
		rgba[i + 3] = (a.coerceIn(0.0, 1.0) * 255).roundToInt().toByte()
	}

	/** Elliptical island with a feathered rim, an alpha groove, an opaque-ink stripe and a transparent lake. */
	private fun structuralRaster(size: Int): ByteArray {
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val r = hypot((px - 0.5) / 0.36, (py - 0.5) / 0.27)
			var alpha = 1.0 - smoothstep(1.0, 1.08, r)
			if (alpha <= 0.004) continue
			val groove = exp(-((px - 0.43) / 0.022).pow(2))
			alpha *= 1.0 - 0.55 * groove
			val lake = hypot((px - 0.60) / 0.085, (py - 0.5) / 0.11)
			if (lake < 1.0) continue
			val inkDistance = abs(px - (0.27 + 0.04 * sin(py * 9.0)))
			val ink = 1.0 - smoothstep(0.004, 0.016, inkDistance)
			var red = 0.80; var green = 0.60; var blue = 0.38
			red = mix(red, 0.08, ink); green = mix(green, 0.06, ink); blue = mix(blue, 0.05, ink)
			put(rgba, size, x, y, red, green, blue, alpha)
		}
		return rgba
	}

	private fun triangleRaster(size: Int): ByteArray {
		val rgba = ByteArray(size * size * 4)
		val ax = 0.16; val ay = 0.20; val bx = 0.88; val by = 0.50; val cx = 0.16; val cy = 0.80
		val feather = 0.025
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val c1 = (bx - ax) * (py - ay) - (by - ay) * (px - ax)
			val c2 = (cx - bx) * (py - by) - (cy - by) * (px - bx)
			val c3 = (ax - cx) * (py - cy) - (ay - cy) * (px - cx)
			val inside = (c1 >= 0 && c2 >= 0 && c3 >= 0) || (c1 <= 0 && c2 <= 0 && c3 <= 0)
			val alpha = if (inside) 1.0 else 0.0
			if (alpha <= 0.0) continue
			put(rgba, size, x, y, 0.75, 0.55, 0.40, alpha)
		}
		// Outside feather ring: paint by distance to the three edges.
		fun edgeDistance(px: Double, py: Double, x0: Double, y0: Double, x1: Double, y1: Double): Double {
			val dx = x1 - x0; val dy = y1 - y0
			val t = (((px - x0) * dx + (py - y0) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
			return hypot(px - x0 - dx * t, py - y0 - dy * t)
		}
		for (y in 0 until size) for (x in 0 until size) {
			val i = (y * size + x) * 4
			if ((rgba[i + 3].toInt() and 0xff) != 0) continue
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val d = min(edgeDistance(px, py, ax, ay, bx, by), min(edgeDistance(px, py, bx, by, cx, cy), edgeDistance(px, py, cx, cy, ax, ay)))
			val alpha = (1.0 - smoothstep(0.0, feather, d)).pow(0.8)
			if (alpha > 0.004) put(rgba, size, x, y, 0.75, 0.55, 0.40, alpha)
		}
		return rgba
	}

	private fun graphVertexCount(graph: PslgGraph): Int =
		graph.loops.sumOf { it.vertices.size } + graph.strokes.sumOf { it.vertices.size }

	@Test
	fun resolutionInvarianceKeepsTopologyAndBudget() {
		val low = assertNotNull(PslgExtraction.extractPslg(256, 256, structuralRaster(256), 8))
		val high = assertNotNull(PslgExtraction.extractPslg(1024, 1024, structuralRaster(1024), 8))
		val mid = assertNotNull(PslgExtraction.extractPslg(512, 512, structuralRaster(512), 8))
		val ultra = assertNotNull(PslgExtraction.extractPslg(2048, 2048, structuralRaster(2048), 8))
		fun summary(label: String, g: PslgGraph) =
			"$label: total=${graphVertexCount(g)} loops=${g.loops.map { "${it.kind}:${it.vertices.size}" }} strokes=${g.strokes.map { "${it.kind}:${it.vertices.size}" }}"
		assertEquals(low.loops.size, high.loops.size, "${summary("256", low)} vs ${summary("1024", high)}")
		assertEquals(low.strokes.size, high.strokes.size, "${summary("256", low)} vs ${summary("1024", high)}")
		assertEquals(low.loops.map { it.kind }, high.loops.map { it.kind })
		assertEquals(low.strokes.map { it.kind }.sorted(), high.strokes.map { it.kind }.sorted())
		val ratio256 = graphVertexCount(high).toDouble() / graphVertexCount(low)
		assertTrue(ratio256 in 0.95..1.05, "Vertex budget drifted 256 vs 1024: ${summary("256", low)} vs ${summary("1024", high)}")
		// Spec Section 7.2 QA #1: 512x512 vs 2048x2048.
		assertEquals(mid.loops.size, ultra.loops.size, "${summary("512", mid)} vs ${summary("2048", ultra)}")
		assertEquals(mid.strokes.size, ultra.strokes.size, "${summary("512", mid)} vs ${summary("2048", ultra)}")
		val ratio512 = graphVertexCount(ultra).toDouble() / graphVertexCount(mid)
		assertTrue(ratio512 in 0.95..1.05, "Vertex budget drifted 512 vs 2048: ${summary("512", mid)} vs ${summary("2048", ultra)}")
	}

	@Test
	fun outerLoopNeverClipsForegroundPixels() {
		val size = 192
		val source = structuralRaster(size)
		val threshold = 8
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, source, threshold))
		for (loop in graph.loops) {
			val area = loop.vertices.indices.sumOf { i ->
				val a = graph.positions[loop.vertices[i]]
				val b = graph.positions[loop.vertices[(i + 1) % loop.vertices.size]]
				a.x * b.y - b.x * a.y
			}
			if (loop.kind == PslgLoopKind.OuterIsland) assertTrue(area > 0.0, "Outer loop must stay CCW")
			if (loop.kind == PslgLoopKind.InnerLake) assertTrue(area < 0.0, "Lake loop must stay CW")
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(size, size, source, threshold,
			MeshSettings(outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 24f)))
		// Every foreground pixel centre above the threshold stays inside the mesh envelope.
		fun inside(x: Double, y: Double): Boolean {
			val p = mesh.positions
			for (t in mesh.indices.indices step 3) {
				val a = mesh.indices[t] * 2; val b = mesh.indices[t + 1] * 2; val c = mesh.indices[t + 2] * 2
				val c1 = (p[b] - p[a]).toDouble() * (y - p[a + 1]) - (p[b + 1] - p[a + 1]).toDouble() * (x - p[a])
				val c2 = (p[c] - p[b]).toDouble() * (y - p[b + 1]) - (p[c + 1] - p[b + 1]).toDouble() * (x - p[b])
				val c3 = (p[a] - p[c]).toDouble() * (y - p[c + 1]) - (p[a + 1] - p[c + 1]).toDouble() * (x - p[c])
				if ((c1 >= -1e-4 && c2 >= -1e-4 && c3 >= -1e-4) || (c1 <= 1e-4 && c2 <= 1e-4 && c3 <= 1e-4)) return true
			}
			return false
		}
		var foreground = 0; var clipped = 0
		for (y in 0 until size) for (x in 0 until size) {
			val alpha = source[(y * size + x) * 4 + 3].toInt() and 0xff
			if (alpha <= threshold) continue
			foreground++
			if (!inside(x + 0.5, y + 0.5)) clipped++
		}
		assertTrue(clipped.toDouble() / foreground <= 0.001, "Outer envelope clipped $clipped of $foreground foreground pixels")
		// Solid interior pixels are fully covered as pixel squares, not only at their centres.
		val solid = ByteArray(source.size)
		for (i in 0 until size * size) {
			if ((source[i * 4 + 3].toInt() and 0xff) <= 128) continue
			solid[i * 4] = source[i * 4]; solid[i * 4 + 1] = source[i * 4 + 1]
			solid[i * 4 + 2] = source[i * 4 + 2]; solid[i * 4 + 3] = source[i * 4 + 3]
		}
		val uncovered = RasterMeshCoverage.uncovered(size, size, solid,
			listOf(DrawableMesh(mesh.positions, mesh.positions, mesh.indices)))
		assertNotNull(uncovered)
		assertTrue(uncovered <= 0.001f, "Outer envelope clipped solid pixel squares: $uncovered")
	}

	@Test
	fun pureStraightEdgeCollapsesToTwoEndpoints() {
		// 1) Exact noiseless rectangle directly through decimation.
		val raw = ArrayList<Point>()
		val width = 120.0; val height = 60.0
		for (i in 0..20) raw += Point(width * i / 20, height)
		for (i in 1..6) raw += Point(width, height - height * i / 6)
		for (i in 1..20) raw += Point(width - width * i / 20, 0.0)
		for (i in 1..6) raw += Point(0.0, height * i / 6)
		val decimated = PslgExtraction.decimateOuterLoop(
			raw = raw,
			pinned = BooleanArray(raw.size),
			fgArea = width * height,
			gamma = 1.0,
			errorCap = 0.025,
			fixedLoops = emptyList(),
			reefPoints = emptyList(),
		)
		assertEquals(4, decimated.size, "Straight rectangle edges must keep only their corner endpoints")
		val corners = decimated.map { it.x to it.y }.toSet()
		assertEquals(setOf(0.0 to 0.0, width to 0.0, width to height, 0.0 to height), corners)

		// 2) Spec Section 7.2 QA #3: rasterized trapezoid with +/-1.5px random jagged noise on its horizontal bottom edge.
		val size = 512
		val rgba = ByteArray(size * size * 4)
		val topY = 120.0; val botY = 390.0
		val topLeft = 170.0; val topRight = 342.0
		val botLeft = 90.0; val botRight = 422.0
		val rng = java.util.Random(42L)
		val bottomJitter = DoubleArray(size) { (rng.nextDouble() * 3.0 - 1.5) }
		for (y in 0 until size) for (x in 0 until size) {
			val px = x + 0.5; val py = y + 0.5
			if (py < topY || py > botY + bottomJitter[x]) continue
			val t = ((py - topY) / (botY - topY)).coerceIn(0.0, 1.0)
			val left = mix(topLeft, botLeft, t)
			val right = mix(topRight, botRight, t)
			if (px in left..right) put(rgba, size, x, y, 0.72, 0.56, 0.42, 1.0)
		}
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, rgba, 8))
		val outer = graph.loops.first { it.kind == PslgLoopKind.OuterIsland }
		val pts = outer.vertices.map { p -> Point(graph.positions[p].x * size, graph.positions[p].y * size) }
		// All vertices sitting along the bottom edge (within 6px of botY) must be only the 2 corner endpoints.
		val bottomInterior = pts.filter { it.y > botY - 6.0 && it.x > botLeft + 12.0 && it.x < botRight - 12.0 }
		assertEquals(0, bottomInterior.size, "Noisy horizontal bottom edge must collapse to 2 endpoints, found interior: $bottomInterior")
	}

	@Test
	fun maxTreeSeparatesFaintBridgedIslandsAndDropsOffshoreReefs() {
		val size = 256
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val d1 = hypot(px - 0.30, py - 0.50)
			val d2 = hypot(px - 0.70, py - 0.50)
			val dReef = hypot(px - 0.50, py - 0.14)
			var alpha = 0.0
			if (d1 < 0.14) alpha = max(alpha, 1.0 - smoothstep(0.11, 0.14, d1))
			if (d2 < 0.14) alpha = max(alpha, 1.0 - smoothstep(0.11, 0.14, d2))
			// Faint haze bridge strictly below featherFoot (0.015) but above noiseFloor (0.008).
			if (px in 0.40..0.60 && abs(py - 0.50) < 0.025) alpha = max(alpha, 0.011)
			// Tiny offshore dirty speck (< 0.35% total opacity mass).
			if (dReef < 0.018) alpha = max(alpha, 0.18)
			if (alpha > 0.0) put(rgba, size, x, y, 0.7, 0.55, 0.45, alpha)
		}
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, rgba, 4))
		val outerLoops = graph.loops.filter { it.kind == PslgLoopKind.OuterIsland }
		assertEquals(2, outerLoops.size, "Two valid islands bridged by faint haze must remain separate and offshore reef must drop")
	}

	@Test
	fun minTreeFillsSpongeMicroporesAndKeepsTrueLakes() {
		val size = 256
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val r = hypot(px - 0.5, py - 0.5)
			var alpha = 1.0 - smoothstep(0.34, 0.38, r)
			if (alpha <= 0.004) continue
			// True transparent lake (area ~3.5% of foreground >> tau_lake 0.20%).
			if (hypot(px - 0.38, py - 0.50) < 0.075) continue
			// Tiny sponge micropore (< 0.20% of total mass).
			if (hypot(px - 0.65, py - 0.42) < 0.012) continue
			// Shallow semi-transparent dip (minAlpha = 0.25 > featherFoot).
			if (hypot(px - 0.65, py - 0.62) < 0.055) alpha *= 0.25
			put(rgba, size, x, y, 0.65, 0.55, 0.48, alpha)
		}
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, rgba, 4))
		val lakes = graph.loops.filter { it.kind == PslgLoopKind.InnerLake }
		assertEquals(1, lakes.size, "Only the true transparent lake should survive Min-Tree filtering")
	}

	@Test
	fun flatPaintedRegionProducesZeroInternalStrokes() {
		val size = 256
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val r = hypot(px - 0.5, py - 0.5)
			val alpha = 1.0 - smoothstep(0.32, 0.36, r)
			if (alpha <= 0.004) continue
			// Subtle gentle flat-region shading without crisp colour boundaries or grooves.
			val shade = 0.96 + 0.04 * py
			put(rgba, size, x, y, 0.85 * shade, 0.70 * shade, 0.58 * shade, alpha)
		}
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, rgba, 8))
		assertEquals(1, graph.loops.size, "Flat shape should emit only its outer silhouette loop")
		assertEquals(0, graph.strokes.size, "Flat-painted region must keep zero internal strokes (Axiom 4)")
	}

	@Test
	fun sharpTipDoesNotOvershootItsFeatherEnvelope() {
		val size = 200
		val featherPx = 0.025 * size
		val pixels = triangleRaster(size)
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, pixels, 8))
		val outer = graph.loops.first { it.kind == PslgLoopKind.OuterIsland }
		val points = outer.vertices.map { graph.positions[it] }
		val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }
		val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
		assertTrue(maxX <= 0.90 + 1.5 * 0.025, "Sharp tip overshot: maxX=$maxX")
		assertTrue(minX >= 0.16 - 1.5 * 0.025, "Sharp tip overshot: minX=$minX")
		assertTrue(minY >= 0.20 - 1.5 * 0.025, "Sharp tip overshot: minY=$minY")
		assertTrue(maxY <= 0.80 + 1.5 * 0.025, "Sharp tip overshot: maxY=$maxY")
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(size, size, pixels, 8,
			MeshSettings(outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 20f)))
		var meshMinX = Float.POSITIVE_INFINITY; var meshMaxX = Float.NEGATIVE_INFINITY
		var meshMinY = Float.POSITIVE_INFINITY; var meshMaxY = Float.NEGATIVE_INFINITY
		for (i in 0 until mesh.positions.size / 2) {
			val x = mesh.positions[i * 2]; val y = mesh.positions[i * 2 + 1]
			meshMinX = min(meshMinX, x); meshMaxX = max(meshMaxX, x)
			meshMinY = min(meshMinY, y); meshMaxY = max(meshMaxY, y)
		}
		val featherLimit = 1.5 * featherPx
		assertTrue(meshMaxX <= size * 0.88 + featherLimit, "Mesh tip spike: $meshMaxX")
		assertTrue(meshMinX >= size * 0.16 - featherLimit, "Mesh left spike: $meshMinX")
		assertTrue(meshMinY >= size * 0.20 - featherLimit, "Mesh top spike: $meshMinY")
		assertTrue(meshMaxY <= size * 0.80 + featherLimit, "Mesh bottom spike: $meshMaxY")
	}

	@Test
	fun pslgIsPlanarValidAndCarriesSharpFlags() {
		val size = 256
		val graph = assertNotNull(PslgExtraction.extractPslg(size, size, structuralRaster(size), 8))
		assertTrue(graph.loops.isNotEmpty())
		assertTrue(graph.loops.any { it.kind == PslgLoopKind.OuterIsland })
		assertTrue(graph.loops.any { it.kind == PslgLoopKind.InnerLake })
		assertTrue(graph.strokes.isNotEmpty())
		val positions = graph.positions
		assertTrue(positions.all { it.x.isFinite() && it.y.isFinite() })
		val segments = ArrayList<Pair<Point, Point>>()
		for (loop in graph.loops) {
			assertTrue(loop.vertices.size >= 3)
			assertEquals(loop.vertices.size, loop.isSharp.size)
			for (v in loop.vertices) assertTrue(v in positions.indices)
			for (i in loop.vertices.indices) {
				segments += positions[loop.vertices[i]] to positions[loop.vertices[(i + 1) % loop.vertices.size]]
			}
		}
		for (stroke in graph.strokes) {
			assertTrue(stroke.vertices.size >= 2)
			for (v in stroke.vertices) assertTrue(v in positions.indices)
			for (i in 0 until stroke.vertices.size - 1) {
				segments += positions[stroke.vertices[i]] to positions[stroke.vertices[i + 1]]
			}
		}
		for (i in segments.indices) {
			val (a, b) = segments[i]
			assertTrue(a != b, "Degenerate segment")
			for (j in i + 1 until segments.size) {
				val (c, d) = segments[j]
				if (segmentsIntersectConflict(a, b, c, d)) {
					throw AssertionError("PSLG segments conflict: $a-$b and $c-$d")
				}
			}
		}
		val outer = graph.loops.first { it.kind == PslgLoopKind.OuterIsland }
		val sharpCount = outer.vertices.indices.count { i ->
			val prev = positions[outer.vertices[(i - 1 + outer.vertices.size) % outer.vertices.size]]
			val curr = positions[outer.vertices[i]]
			val next = positions[outer.vertices[(i + 1) % outer.vertices.size]]
			val v1x = curr.x - prev.x; val v1y = curr.y - prev.y
			val v2x = next.x - curr.x; val v2y = next.y - curr.y
			val cosTurn = (v1x * v2x + v1y * v2y) / (hypot(v1x, v1y) * hypot(v2x, v2y)).coerceAtLeast(1e-12)
			val turnDegrees = Math.toDegrees(kotlin.math.acos(cosTurn.coerceIn(-1.0, 1.0)))
			outer.isSharp[i] || turnDegrees > 38.0
		}
		assertTrue(sharpCount >= outer.isSharp.count { it }, "Sharp flags must cover large turns")
		// Spec Section 7.2 QA #5: PSLG must pass constrained Delaunay triangulation with every loop and stroke edge constrained.
		val cdtLoops = graph.loops.filter { it.kind != PslgLoopKind.MaterialPatch }.map { it.vertices }
		val cdtConstraints = ArrayList<Edge>()
		for (loop in graph.loops) if (loop.kind == PslgLoopKind.MaterialPatch) {
			for (i in loop.vertices.indices) cdtConstraints += edgeOf(loop.vertices[i], loop.vertices[(i + 1) % loop.vertices.size])
		}
		for (stroke in graph.strokes) {
			for (i in 0 until stroke.vertices.size - 1) cdtConstraints += edgeOf(stroke.vertices[i], stroke.vertices[i + 1])
		}
		val cdtPoints = positions.map { Point(it.x * size, it.y * size) }
		val attempt = ConstrainedTriangulator.attempt(cdtPoints, cdtLoops, cdtConstraints)
		assertNotNull(attempt.mesh, "PSLG failed CDT constraint recovery: ${attempt.failure}")
	}

	private fun segmentsIntersectConflict(a: Point, b: Point, c: Point, d: Point): Boolean {
		val shared = setOf(a, b).intersect(setOf(c, d))
		if (segmentsProperlyIntersect(a, b, c, d)) return true
		if (a == c && b == d || a == d && b == c) return true
		for (p in listOf(c, d)) {
			if (p in shared) continue
			if (pointOnSegment(p, a, b)) return true
		}
		for (p in listOf(a, b)) {
			if (p in shared) continue
			if (pointOnSegment(p, c, d)) return true
		}
		return false
	}

	@Test
	fun nestedIslandInsideLakeDoesNotDropOuterIsland() {
		// Regression test for complex back hair / strapped footwear where an island sits inside another island's lake.
		val size = 256
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			val px = (x + 0.5) / size; val py = (y + 0.5) / size
			val rOuter = hypot(px - 0.5, py - 0.5)
			val rLake = hypot(px - 0.5, py - 0.5)
			val inOuter = rOuter < 0.42 && rLake > 0.22
			val inNested = hypot(px - 0.5, py - 0.5) < 0.10
			if (inOuter || inNested) put(rgba, size, x, y, 0.72, 0.58, 0.46, 1.0)
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8, MeshSettings()))
		assertEquals(3, mesh.boundaryLoops.size, "Outer ring, its lake, and the nested inner island must all survive")
		val uncovered = RasterMeshCoverage.uncovered(size, size, rgba,
			listOf(DrawableMesh(mesh.positions, mesh.positions, mesh.indices)))
		assertNotNull(uncovered)
		assertTrue(uncovered < 0.01f, "Nested island must not cause the outer island to be dropped: uncovered=$uncovered")
	}

	@Test
	fun slenderCurvedRibbonAndBottleneckLimbBuildStructuredPairedRows() {
		// 1) Curved eyebrow / eyelash ribbon -> paired 3-row strip with center spine and high triangle compactness.
		val w = 220; val h = 90
		val brow = ByteArray(w * h * 4)
		for (y in 0 until h) for (x in 0 until w) {
			val px = x + 0.5; val py = y + 0.5
			if (px < 24.0 || px > 196.0) continue
			val t = (px - 24.0) / 172.0
			val cy = 54.0 - 18.0 * sin(t * Math.PI)
			val halfW = 7.5 * sin(t * Math.PI).coerceAtLeast(0.15).pow(0.45)
			val d = abs(py - cy)
			if (d <= halfW + 1.5) {
				val a = if (d <= halfW) 1.0 else (1.0 - (d - halfW) / 1.5)
				put(brow, w, x, y, 0.25, 0.18, 0.15, a)
			}
		}
		val browMesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, brow, 8, MeshSettings()))
		val browVerts = browMesh.positions.size / 2
		val browBnd = browMesh.boundaryLoops.sumOf { it.size }
		assertTrue(browVerts > browBnd, "Curved brow ribbon must contain a structured interior center spine ($browVerts vs bnd $browBnd)")
		// Every triangle in the paired ribbon must be reasonably compact (no needle-thin slivers).
		var minComp = Double.POSITIVE_INFINITY
		for (t in browMesh.indices.indices step 3) {
			val a = Point(browMesh.positions[browMesh.indices[t] * 2].toDouble(), browMesh.positions[browMesh.indices[t] * 2 + 1].toDouble())
			val b = Point(browMesh.positions[browMesh.indices[t + 1] * 2].toDouble(), browMesh.positions[browMesh.indices[t + 1] * 2 + 1].toDouble())
			val c = Point(browMesh.positions[browMesh.indices[t + 2] * 2].toDouble(), browMesh.positions[browMesh.indices[t + 2] * 2 + 1].toDouble())
			val longest = max(distance(a, b), max(distance(b, c), distance(c, a))).coerceAtLeast(1e-9)
			val comp = abs(cross(a, b, c)) / (longest * longest)
			if (comp < minComp) minComp = comp
		}
		assertTrue(minComp > 0.12, "Paired ribbon triangles must stay compact without slivers: minComp=$minComp")

		// 2) Vertical limb with an elbow bottleneck in the middle -> structured multi-column strip with hinge cluster.
		val lw = 120; val lh = 360
		val limb = ByteArray(lw * lh * 4)
		for (y in 0 until lh) for (x in 0 until lw) {
			val px = x + 0.5; val py = y + 0.5
			if (py < 24.0 || py > 336.0) continue
			val t = (py - 24.0) / 312.0
			val pinch = 1.0 - 0.34 * exp(-((t - 0.5) / 0.08).pow(2))
			val halfW = 24.0 * pinch * sin(t * Math.PI).coerceAtLeast(0.35).pow(0.25)
			if (abs(px - 60.0) <= halfW) put(limb, lw, x, y, 0.85, 0.72, 0.62, 1.0)
		}
		val limbMesh = assertNotNull(AdaptiveMeshGenerator.generate(lw, lh, limb, 8, MeshSettings()))
		val limbVerts = limbMesh.positions.size / 2
		val limbBnd = limbMesh.boundaryLoops.sumOf { it.size }
		assertTrue(limbVerts > limbBnd + 6, "Limb ribbon must generate structured interior columns ($limbVerts vs bnd $limbBnd)")
		// Check vertices cluster near the elbow bottleneck (y ≈ 180).
		var hingeNear = 0
		for (i in 0 until limbVerts) {
			val y = limbMesh.positions[i * 2 + 1]
			if (y in 160f..200f) hingeNear++
		}
		assertTrue(hingeNear >= 8, "Elbow bottleneck must receive dense transverse hinge stations, got $hingeNear")
	}

	@Test
	fun multiLayerAndFillParametersRemainEffective() {
		val size = 160
		val rgba = ByteArray(size * size * 4)
		for (y in 0 until size) for (x in 0 until size) {
			if (x in 20 until 140 && y in 25 until 135) put(rgba, size, x, y, 0.7, 0.55, 0.4, 1.0)
		}
		val double = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
			MeshSettings(edgeMode = MeshEdgeMode.DOUBLE, edgeWidth = 12f, outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 24f)))
		val triple = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
			MeshSettings(edgeMode = MeshEdgeMode.TRIPLE, edgeWidth = 12f, outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 24f)))
		assertTrue(double.innerLoops.isNotEmpty(), "DOUBLE must keep its inner contour row")
		assertTrue(triple.middleLoops.isNotEmpty(), "TRIPLE must keep its middle contour row")
		assertTrue(triple.innerLoops.isNotEmpty(), "TRIPLE must keep its inner contour row")
		val single = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
			MeshSettings(outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 24f)))
		assertTrue(single.innerLoops.isEmpty() && single.middleLoops.isEmpty())
		val coarse = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
			MeshSettings(maxEdgeDistance = 6f, outerMargin = 0f, interiorDensity = 40f,
				fillParameters = MeshFillParameters(poisson = PoissonFillParameters(edgeRatio = 1f, gradation = 1f)))))
		val fine = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
			MeshSettings(maxEdgeDistance = 6f, outerMargin = 0f, interiorDensity = 40f,
				fillParameters = MeshFillParameters(poisson = PoissonFillParameters(edgeRatio = 3f, gradation = 1f)))))
		assertTrue(fine.positions.size != coarse.positions.size, "edgeRatio must affect interior fill density")
		for (algorithm in MeshFillAlgorithm.entries) {
			val mesh = assertNotNull(AdaptiveMeshGenerator.generate(size, size, rgba, 8,
				MeshSettings(outerMargin = 0f, maxEdgeDistance = 6f, interiorDensity = 32f, fillAlgorithm = algorithm)))
			assertTrue(mesh.indices.isNotEmpty(), "Fill algorithm $algorithm produced no triangles")
		}
	}
}
