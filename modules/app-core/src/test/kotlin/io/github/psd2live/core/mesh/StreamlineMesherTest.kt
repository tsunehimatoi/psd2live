/**
 * Tests streamline-based adaptive mesh generation for interior graph connectivity,
 * crease preservation, downsampling stability, edge modes, and parameter tuning.
 */
package io.github.psd2live.core.mesh

import io.github.psd2live.core.AdaptiveMeshGenerator
import io.github.psd2live.document.MeshEdgeMode
import io.github.psd2live.document.MeshSettings
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamlineMesherTest {
	private fun blankRgba(w: Int, h: Int): ByteArray = ByteArray(w * h * 4)

	private fun putPixel(rgba: ByteArray, w: Int, x: Int, y: Int, r: Int, g: Int, b: Int, a: Int = 255) {
		val o = (y * w + x) * 4
		rgba[o] = r.toByte()
		rgba[o + 1] = g.toByte()
		rgba[o + 2] = b.toByte()
		rgba[o + 3] = a.toByte()
	}

	private data class RedGraphStats(val interiorCount: Int, val components: Int, val deg1: Int, val deg0: Int)

	private fun analyzeInteriorGraph(res: AdaptiveMeshGenerator.Result): RedGraphStats {
		val n = res.positions.size / 2
		val boundary = HashSet<Int>()
		for (lp in res.boundaryLoops) for (id in lp) boundary += id
		val interior = (0 until n).filter { it !in boundary }.toSet()
		if (interior.isEmpty()) return RedGraphStats(0, 0, 0, 0)

		val adj = HashMap<Int, MutableSet<Int>>()
		for (v in interior) adj[v] = HashSet()
		val idx = res.indices
		var t = 0
		while (t + 2 < idx.size) {
			val tri = intArrayOf(idx[t], idx[t + 1], idx[t + 2])
			for (k in 0 until 3) {
				val a = tri[k]; val b = tri[(k + 1) % 3]
				if (a in interior && b in interior) {
					adj.getValue(a).add(b)
					adj.getValue(b).add(a)
				}
			}
			t += 3
		}
		var deg0 = 0; var deg1 = 0
		for ((_, nbs) in adj) {
			if (nbs.isEmpty()) deg0++
			else if (nbs.size == 1) deg1++
		}
		val visited = HashSet<Int>()
		var comps = 0
		for (v in interior) {
			if (!visited.add(v)) continue
			comps++
			val q = ArrayDeque<Int>()
			q += v
			while (q.isNotEmpty()) {
				val cur = q.removeFirst()
				for (nb in adj.getValue(cur)) if (visited.add(nb)) q += nb
			}
		}
		return RedGraphStats(interior.size, comps, deg1, deg0)
	}

	@Test
	fun annularRingFormsSingleUnbrokenClosedInteriorCycle() {
		val w = 128; val h = 128
		val rgba = blankRgba(w, h)
		val cx = 64.0; val cy = 64.0
		for (y in 0 until h) {
			for (x in 0 until w) {
				val r = hypot(x - cx, y - cy)
				if (r in 26.0..48.0) putPixel(rgba, w, x, y, 220, 140, 140, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val stats = analyzeInteriorGraph(mesh)
		assertTrue(stats.interiorCount >= 8, "Expected ring interior vertices, got ${stats.interiorCount}")
		assertEquals(1, stats.components, "Annular ring interior must be 1 connected component: $stats")
		assertEquals(0, stats.deg1, "Closed ring interior must have no broken endpoints: $stats")
		assertEquals(0, stats.deg0, "Closed ring interior must have no isolated vertices: $stats")
	}

	@Test
	fun curvedRibbonFormsSingleUnbrokenInteriorSpine() {
		val w = 160; val h = 96
		val rgba = blankRgba(w, h)
		for (y in 0 until h) {
			for (x in 16 until 144) {
				val t = (x - 16.0) / 128.0
				val cy = 58.0 - 26.0 * sin(t * Math.PI)
				val halfWidth = 10.5
				if (abs(y - cy) <= halfWidth) putPixel(rgba, w, x, y, 160, 110, 90, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val stats = analyzeInteriorGraph(mesh)
		assertTrue(stats.interiorCount >= 4, "Expected ribbon spine vertices, got ${stats.interiorCount}")
		assertEquals(1, stats.components, "Ribbon interior spine must be 1 connected component: $stats")
		assertEquals(2, stats.deg1, "Ribbon open spine must have exactly 2 endpoints: $stats")
		assertEquals(0, stats.deg0, "Ribbon spine must have no isolated vertices: $stats")
	}

	@Test
	fun flatUniformOvalUsesMinimalSymmetricInterior() {
		val w = 220; val h = 260
		val rgba = blankRgba(w, h)
		val cx = 110.0; val cy = 130.0
		for (y in 0 until h) {
			for (x in 0 until w) {
				val nx = (x - cx) / 76.0
				val ny = (y - cy) / 96.0
				if (nx * nx + ny * ny <= 1.0) putPixel(rgba, w, x, y, 235, 200, 185, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val stats = analyzeInteriorGraph(mesh)
		assertTrue(stats.interiorCount in 3..16, "Flat uniform oval should stay minimal, got ${stats.interiorCount}")
		assertEquals(1, stats.components, "Flat interior should remain connected: $stats")
	}

	@Test
	fun fourPointThinArmStarCollapsesToSingleCenterHub() {
		val w = 128; val h = 128
		val rgba = blankRgba(w, h)
		val cx = 64.0; val cy = 64.0
		for (y in 0 until h) {
			for (x in 0 until w) {
				val dx = abs(x - cx); val dy = abs(y - cy)
				val inH = dx <= 46.0 && dy <= 13.0 * (1.0 - dx / 52.0)
				val inV = dy <= 46.0 && dx <= 13.0 * (1.0 - dy / 52.0)
				if (inH || inV) putPixel(rgba, w, x, y, 250, 210, 120, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val stats = analyzeInteriorGraph(mesh)
		assertEquals(1, stats.interiorCount, "Thin-armed 4-point star should collapse to 1 center vertex: $stats")
	}

	@Test
	fun multiBranchArchHairKeepsContinuousBranchedSpine() {
		// Unsplit multi-branch hair crown + 4 hanging curved locks: must NOT collapse into isolated peaks.
		val w = 320; val h = 320
		val rgba = blankRgba(w, h)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val dx = (x - 160.0) / 110.0
				val dy = (y - 95.0) / 72.0
				val inCrown = y <= 120 && dx * dx + dy * dy <= 1.0 && !((x - 160.0) * (x - 160.0) / (58.0 * 58.0) + (y - 125.0) * (y - 125.0) / (52.0 * 52.0) <= 1.0)
				val lock1 = y in 90..285 && abs(x - (62.0 + 18.0 * kotlin.math.sin((y - 90.0) / 55.0))) <= 18.0 * (1.0 - (y - 90.0) / 260.0)
				val lock2 = y in 90..285 && abs(x - (258.0 - 18.0 * kotlin.math.sin((y - 90.0) / 55.0))) <= 18.0 * (1.0 - (y - 90.0) / 260.0)
				val lock3 = y in 85..225 && abs(x - (108.0 - 12.0 * kotlin.math.sin((y - 85.0) / 48.0))) <= 16.0 * (1.0 - (y - 85.0) / 195.0)
				val lock4 = y in 85..225 && abs(x - (212.0 + 12.0 * kotlin.math.sin((y - 85.0) / 48.0))) <= 16.0 * (1.0 - (y - 85.0) / 195.0)
				if (inCrown || lock1 || lock2 || lock3 || lock4) {
					putPixel(rgba, w, x, y, 220, 225, 245, 255)
				}
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val stats = analyzeInteriorGraph(mesh)
		assertTrue(stats.interiorCount >= 14, "Multi-branch hair must keep continuous branched spines, got $stats")
		assertTrue(stats.components <= 2, "Multi-branch hair interior should stay connected, got $stats")
	}

	@Test
	fun internalDarkCreaseLinesAttractInteriorVertices() {
		val w = 160; val h = 180
		val rgba = blankRgba(w, h)
		// Wide rounded palm/cloth shape with two vertical dark crease lines running cleanly inside.
		for (y in 20 until 160) {
			for (x in 24 until 136) {
				val nx = (x - 80.0) / 56.0
				val ny = (y - 90.0) / 70.0
				if (nx * nx + ny * ny <= 1.0) {
					val onCrease = (abs(x - 62) <= 1 || abs(x - 98) <= 1) && y in 36..144
					if (onCrease) putPixel(rgba, w, x, y, 35, 30, 35, 255)
					else putPixel(rgba, w, x, y, 240, 200, 195, 255)
				}
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val boundary = mesh.boundaryLoops.flatMap { it.toList() }.toSet()
		val n = mesh.positions.size / 2
		var onLeftCrease = 0
		var onRightCrease = 0
		for (i in 0 until n) {
			if (i in boundary) continue
			val px = mesh.positions[i * 2].toDouble()
			val py = mesh.positions[i * 2 + 1].toDouble()
			if (py in 34.0..146.0) {
				if (abs(px - 62.0) <= 3.5) onLeftCrease++
				if (abs(px - 98.0) <= 3.5) onRightCrease++
			}
		}
		assertTrue(onLeftCrease >= 2 && onRightCrease >= 2,
			"Expected interior vertices aligned along both dark creases, got left=$onLeftCrease right=$onRightCrease")
	}

	@Test
	fun materialCreaseLoopPreservesSharpPocketCorners() {
		// Wide garment panel containing a U-shaped pocket outline with two crisp 90-degree top corners.
		val w = 320; val h = 320
		val rgba = blankRgba(w, h)
		val topY = 92; val leftX = 96; val rightX = 224; val sideBottomY = 178
		val centerX = 160.0; val arcRx = 64.0; val arcRy = 52.0
		for (y in 20 until 300) {
			for (x in 20 until 300) {
				val onTop = y in (topY - 2)..(topY + 2) && x in (leftX - 1)..(rightX + 1)
				val onLeft = x in (leftX - 2)..(leftX + 2) && y in topY..sideBottomY
				val onRight = x in (rightX - 2)..(rightX + 2) && y in topY..sideBottomY
				val dx = (x - centerX) / arcRx
				val dy = (y - sideBottomY.toDouble()) / arcRy
				val rad = hypot(dx, dy)
				val onArc = y >= sideBottomY && abs(rad - 1.0) <= 0.045
				if (onTop || onLeft || onRight || onArc) {
					putPixel(rgba, w, x, y, 25, 25, 30, 255)
				} else {
					putPixel(rgba, w, x, y, 245, 245, 250, 255)
				}
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertTrue(mesh.structureEdges.isNotEmpty(), "Pocket outline should produce structure edges")
		val structVerts = mesh.structureEdges.toSet()
		fun minDistToCorner(cx: Double, cy: Double): Double =
			structVerts.minOf { idx ->
				hypot(mesh.positions[idx * 2] - cx, mesh.positions[idx * 2 + 1] - cy)
			}
		val dLeft = minDistToCorner(leftX.toDouble(), topY.toDouble())
		val dRight = minDistToCorner(rightX.toDouble(), topY.toDouble())
		assertTrue(dLeft <= 5.5, "Top-left 90-degree pocket corner must keep a structure vertex, nearest dist=$dLeft")
		assertTrue(dRight <= 5.5, "Top-right 90-degree pocket corner must keep a structure vertex, nearest dist=$dRight")
	}

	@Test
	fun wideSpikyDomeFormsNestedConcentricShellsInsteadOfSpiderweb() {
		// Wide shaded dome with jagged bottom tips and tiny outer-fringe pinholes: must form clean nested
		// concentric EDT shells + optional central core spine (NOT a spiky multi-branch medial spiderweb).
		val w = 320; val h = 380
		val rgba = blankRgba(w, h)
		for (y in 20 until 355) {
			for (x in 24 until 296) {
				val t = (y - 20.0) / 335.0
				val halfW = if (y < 110) {
					val ny = (110.0 - y) / 90.0
					92.0 * kotlin.math.sqrt((1.0 - ny * ny).coerceAtLeast(0.0))
				} else {
					92.0 + 38.0 * ((y - 110.0) / 245.0)
				}
				val dx = abs(x - 160.0)
				val spike = if (y > 290) 24.0 * abs(sin((x - 30.0) * 0.11)) else 0.0
				val inDome = dx <= halfW && y <= 330 + spike
				if (!inDome) continue
				// Tiny outer-fringe pinholes (<0.5% area) like wispy hair curl gaps must NOT trigger hollow-ring thinning!
				val leftHole = hypot(x - 52.0, y - 265.0) <= 5.5
				val rightHole = hypot(x - 268.0, y - 265.0) <= 5.5
				if (leftHole || rightHole) continue
				// Subtle 2-tone cel shading arch inside
				val innerShade = dx <= halfW * 0.68 && y >= 115
				if (innerShade) putPixel(rgba, w, x, y, 185, 190, 205, 255)
				else putPixel(rgba, w, x, y, 245, 246, 250, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertTrue(mesh.structureEdges.isNotEmpty(), "Wide shaded dome should emit concentric shell structure edges")
		val structAdj = HashMap<Int, MutableSet<Int>>()
		var i = 0
		while (i + 1 < mesh.structureEdges.size) {
			val u = mesh.structureEdges[i]; val v = mesh.structureEdges[i + 1]
			structAdj.getOrPut(u) { HashSet() }.add(v)
			structAdj.getOrPut(v) { HashSet() }.add(u)
			i += 2
		}
		val leafCount = structAdj.values.count { it.size == 1 }
		val branchCount = structAdj.values.count { it.size >= 3 }
		assertTrue(leafCount <= 4, "Concentric shells + center spine must not form a spiky spiderweb, deg1=$leafCount")
		assertEquals(0, branchCount, "Concentric shells must have zero chaotic medial branch junctions, deg>=3=$branchCount")
	}

	@Test
	fun wideCrownArchKeepsCreaseCrossingsAndPrunesSawtoothTwigs() {
		// Wide-crown arch tapering into two sidebangs with 2 vertical crown dark parting lines and small inner sawtooth notches.
		val w = 360; val h = 340
		val rgba = blankRgba(w, h)
		for (y in 18 until 322) {
			for (x in 18 until 342) {
				val cx = 180.0
				val dx = x - cx
				val outerR = hypot(dx / 145.0, (y - 165.0) / 145.0)
				val innerR = hypot(dx / 72.0, (y - 195.0) / 96.0)
				val inCrown = y <= 175 && outerR <= 1.0 && innerR >= 1.0
				val sideCenterL = 78.0 + 10.0 * sin((y - 140.0) / 60.0)
				val sideCenterR = 282.0 - 10.0 * sin((y - 140.0) / 60.0)
				val taper = (1.0 - ((y - 140.0) / 195.0).coerceIn(0.0, 0.85))
				val tooth = if (y in 210..295) 9.0 * abs(sin(y * 0.16)) else 0.0
				val inLeft = y in 130..312 && x >= sideCenterL - 26.0 * taper && x <= sideCenterL + 22.0 * taper + tooth
				val inRight = y in 130..312 && x <= sideCenterR + 26.0 * taper && x >= sideCenterR - 22.0 * taper - tooth
				if (!(inCrown || inLeft || inRight)) continue
				val onParting = y in 26..102 && (abs(x - 146) <= 1 || abs(x - 214) <= 1)
				if (onParting) putPixel(rgba, w, x, y, 45, 48, 56, 255)
				else putPixel(rgba, w, x, y, 246, 247, 252, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertTrue(mesh.structureEdges.isNotEmpty(), "Wide-crown arch should produce structure edges")
		val structVerts = mesh.structureEdges.toSet()
		val crownStructCount = structVerts.count { idx ->
			val px = mesh.positions[idx * 2].toDouble()
			val py = mesh.positions[idx * 2 + 1].toDouble()
			px in 110.0..250.0 && py in 24.0..108.0
		}
		assertTrue(crownStructCount >= 6, "Wide crown should carry arch + parting/flanking structure vertices, got $crownStructCount")
		// Check lower sidebangs remain clean spines without exploding into sawtooth twigs.
		val structAdj = HashMap<Int, MutableSet<Int>>()
		var i = 0
		while (i + 1 < mesh.structureEdges.size) {
			val u = mesh.structureEdges[i]; val v = mesh.structureEdges[i + 1]
			structAdj.getOrPut(u) { HashSet() }.add(v)
			structAdj.getOrPut(v) { HashSet() }.add(u)
			i += 2
		}
		val lowerTwigs = structAdj.entries.count { (v, nbs) ->
			nbs.size >= 3 && mesh.positions[v * 2 + 1] > 210f
		}
		assertTrue(lowerTwigs <= 2, "Serrated sidebang tips should prune minor sawtooth twigs, got $lowerTwigs junctions below y=210")
	}

	@Test
	fun thinOnePixelCreasesSurviveDownsamplingAndCrossArchCleanly() {
		// 540x500 arch (forces ~2.1x field downsampling): 1px dark vertical parting lines must NOT be skipped
		// by downsampling, and must cross the horizontal medial arch at shared planar vertices.
		val w = 540; val h = 500
		val rgba = blankRgba(w, h)
		for (y in 24 until 470) {
			for (x in 24 until 516) {
				val dx = x - 270.0
				val outerR = hypot(dx / 215.0, (y - 245.0) / 220.0)
				val innerR = hypot(dx / 110.0, (y - 285.0) / 140.0)
				val inCrown = y <= 265 && outerR <= 1.0 && innerR >= 1.0
				val inLeft = y in 200..455 && abs(x - 102.0) <= 38.0 * (1.0 - ((y - 200.0) / 310.0).coerceIn(0.0, 0.78))
				val inRight = y in 200..455 && abs(x - 438.0) <= 38.0 * (1.0 - ((y - 200.0) / 310.0).coerceIn(0.0, 0.78))
				if (!(inCrown || inLeft || inRight)) continue
				val on1pxParting = y in 36..158 && (x == 216 || x == 324)
				if (on1pxParting) putPixel(rgba, w, x, y, 40, 42, 48, 255)
				else putPixel(rgba, w, x, y, 248, 248, 252, 255)
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertTrue(mesh.structureEdges.isNotEmpty(), "Downsampled arch with 1px partings should emit structure edges")
		val structVerts = mesh.structureEdges.toSet()
		val leftHits = structVerts.count { idx ->
			abs(mesh.positions[idx * 2] - 216f) <= 5.5f && mesh.positions[idx * 2 + 1] in 36f..158f
		}
		val rightHits = structVerts.count { idx ->
			abs(mesh.positions[idx * 2] - 324f) <= 5.5f && mesh.positions[idx * 2 + 1] in 36f..158f
		}
		assertTrue(leftHits >= 2 && rightHits >= 2,
			"Both 1px vertical parting lines must survive downsampling, got leftHits=$leftHits rightHits=$rightHits")
	}

	@Test
	fun generationIsDeterministicAndSupportsEdgeModesAndCoverAllAlpha() {
		val w = 96; val h = 96
		val rgba = blankRgba(w, h)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val r = hypot(x - 48.0, y - 48.0)
				if (r <= 34.0) {
					val shade = (180 + 40 * cos(x * 0.25) * sin(y * 0.25)).toInt()
					putPixel(rgba, w, x, y, shade, 150, 170, 255)
				}
			}
		}
		val a = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val b = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertContentEquals(a.positions, b.positions)
		assertContentEquals(a.indices, b.indices)

		val dbl = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(edgeMode = MeshEdgeMode.DOUBLE)))
		assertTrue(dbl.indices.isNotEmpty() && dbl.innerLoops.isNotEmpty())
		assertTrue(a.edgeBandEdges.isEmpty(), "SINGLE edge mode should not emit multi-layer edgeBandEdges")
		assertTrue(dbl.edgeBandEdges.isNotEmpty() && dbl.edgeBandEdges.size % 2 == 0,
			"DOUBLE edge mode must emit multi-layer edgeBandEdges for rings and cross links")
		val trp = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(edgeMode = MeshEdgeMode.TRIPLE)))
		assertTrue(trp.indices.isNotEmpty() && trp.middleLoops.isNotEmpty() && trp.innerLoops.isNotEmpty())
		assertTrue(trp.edgeBandEdges.size > dbl.edgeBandEdges.size,
			"TRIPLE edge mode should emit more edgeBandEdges than DOUBLE")
		val cover = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(), coverAllAlpha = true))
		assertTrue(cover.indices.isNotEmpty())
	}

	@Test
	fun darkFabricPleatCrossesLightHemStripeCleanlyWithoutWhiteShadowWhiskers() {
		// Synthetic pleated dark-fabric garment (460x420):
		// - Dark charcoal fabric with a dark vertical pleat line crossing a bright horizontal lower hem stripe
		// - White upper cloth panel containing a faint soft interior shadow (must NOT sprout dead-end whiskers!)
		val w = 460; val h = 420
		val rgba = blankRgba(w, h)
		for (y in 20 until 396) {
			val t = (y - 20.0) / 376.0
			val halfW = 115.0 + 90.0 * t
			val x0 = (230.0 - halfW).toInt()
			val x1 = (230.0 + halfW).toInt()
			for (x in x0..x1) {
				val inWhitePanel = y in 26..240 && abs(x - 230.0) <= 82.0 + 28.0 * ((y - 26.0) / 214.0)
				val inHemStripe = y in 300..356
				val onPleat = (x in 118..120 || x in 338..340) && y in 180..390
				when {
					inWhitePanel -> {
						// Soft light-grey interior shadow arc near bottom of white panel (should be suppressed!)
						val dShadow = abs(y - 210.0)
						val c = if (dShadow < 10.0 && abs(x - 230.0) < 75.0) 232 else 248
						putPixel(rgba, w, x, y, c, c, (c + 3).coerceAtMost(255), 255)
					}
					onPleat -> putPixel(rgba, w, x, y, 12, 12, 16, 255)
					inHemStripe -> putPixel(rgba, w, x, y, 236, 238, 246, 255)
					else -> putPixel(rgba, w, x, y, 54, 54, 58, 255)
				}
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		assertTrue(mesh.structureEdges.isNotEmpty(), "Pleated garment must emit material crease structure edges")
		val structVerts = mesh.structureEdges.toSet()
		val topHemHits = structVerts.count { idx ->
			abs(mesh.positions[idx * 2 + 1] - 300f) <= 9f && mesh.positions[idx * 2] in 80f..380f
		}
		val leftPleatHits = structVerts.count { idx ->
			abs(mesh.positions[idx * 2] - 119f) <= 9f && mesh.positions[idx * 2 + 1] in 200f..380f
		}
		val rightPleatHits = structVerts.count { idx ->
			abs(mesh.positions[idx * 2] - 339f) <= 9f && mesh.positions[idx * 2 + 1] in 200f..380f
		}
		val whitePanelWhiskers = structVerts.count { idx ->
			mesh.positions[idx * 2] in 165f..295f && mesh.positions[idx * 2 + 1] in 70f..222f
		}
		assertTrue(topHemHits >= 3, "Horizontal hem boundary should form a continuous streamline, got topHemHits=$topHemHits")
		assertTrue(leftPleatHits >= 2 && rightPleatHits >= 2,
			"Dark-fabric vertical pleats crossing the light hem must be traced cleanly, got left=$leftPleatHits right=$rightPleatHits")
		assertEquals(0, whitePanelWhiskers, "Faint light-grey shadow inside white panel should not sprout interior whiskers")
	}

	@Test
	fun wideRangeBackboneBudgetScalesDensityMonotonicallyWithoutDroppingCreases() {
		// 280x260 garment panel with a clear interior pocket crease: dialing Backbone Budget from 30% -> 100% -> 300%
		// should smoothly scale vertex count monotonically without dropping the material crease backbone.
		val w = 280; val h = 260
		val rgba = blankRgba(w, h)
		for (y in 20 until 240) {
			for (x in 24 until 256) {
				val onPocket = (y in 90..176 && (x in 92..94 || x in 186..188)) ||
					(x in 92..188 && (y in 90..92 || y in 174..176))
				if (onPocket) putPixel(rgba, w, x, y, 22, 22, 26, 255)
				else putPixel(rgba, w, x, y, 240, 242, 248, 255)
			}
		}
		val sparse = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(maxEdgeDistance = 20f))) // 30%
		val standard = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(maxEdgeDistance = 6f))) // 100%
		val ultraFine = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(maxEdgeDistance = 2f))) // 300%

		val nSparse = sparse.positions.size / 2
		val nStandard = standard.positions.size / 2
		val nFine = ultraFine.positions.size / 2
		assertTrue(nSparse < nStandard && nStandard < nFine,
			"Wide-range Backbone Budget should scale vertex count monotonically: sparse=$nSparse standard=$nStandard ultraFine=$nFine")
		assertTrue(sparse.structureEdges.isNotEmpty() && standard.structureEdges.isNotEmpty() && ultraFine.structureEdges.isNotEmpty(),
			"Material crease backbone must remain intact across 30%..300% Backbone Budget")
	}

	@Test
	fun streamlineAdvancedParametersControlCreasesCornersBandsAndCap() {
		val w = 240; val h = 240
		val rgba = blankRgba(w, h)
		for (y in 24 until 216) {
			for (x in 24 until 216) {
				// Asymmetric off-center dark crease (does not coincide with concentric EDT shells)
				val onSeam = (y in 134..136 && x in 40..200) || (x in 105..107 && y in 40..200)
				if (onSeam) putPixel(rgba, w, x, y, 22, 22, 26, 255)
				else putPixel(rgba, w, x, y, 240, 242, 248, 255)
			}
		}
		// 1) creaseSensitivity = 0 disables material creases; default (1.0) detects the asymmetric crossing creases.
		val withCreases = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings()))
		val noCreases = assertNotNull(AdaptiveMeshGenerator.generate(
			w, h, rgba, 8,
			MeshSettings(fillParameters = io.github.psd2live.document.MeshFillParameters(
				streamline = io.github.psd2live.document.StreamlineParameters(creaseSensitivity = 0f),
			)),
		))
		val seamHitsOn = withCreases.structureEdges.toSet().count { idx ->
			val x = withCreases.positions[idx * 2]; val y = withCreases.positions[idx * 2 + 1]
			abs(x - 106f) <= 5f && y in 55f..185f
		}
		val seamHitsOff = noCreases.structureEdges.toSet().count { idx ->
			val x = noCreases.positions[idx * 2]; val y = noCreases.positions[idx * 2 + 1]
			abs(x - 106f) <= 5f && y in 55f..185f
		}
		assertTrue(seamHitsOn >= 3, "Default creaseSensitivity should trace asymmetric dark seam, got $seamHitsOn")
		assertTrue(seamHitsOff < seamHitsOn,
			"creaseSensitivity=0 should suppress texture crease extraction (off=$seamHitsOff vs on=$seamHitsOn)")

		// 2) edgeBandStepRatio controls DOUBLE edge-band density along the rim.
		val denseBand = assertNotNull(AdaptiveMeshGenerator.generate(
			w, h, rgba, 8,
			MeshSettings(
				edgeMode = MeshEdgeMode.DOUBLE,
				edgeWidth = 10f,
				fillParameters = io.github.psd2live.document.MeshFillParameters(
					streamline = io.github.psd2live.document.StreamlineParameters(edgeBandStepRatio = 0.7f),
				),
			),
		))
		val sparseBand = assertNotNull(AdaptiveMeshGenerator.generate(
			w, h, rgba, 8,
			MeshSettings(
				edgeMode = MeshEdgeMode.DOUBLE,
				edgeWidth = 10f,
				fillParameters = io.github.psd2live.document.MeshFillParameters(
					streamline = io.github.psd2live.document.StreamlineParameters(edgeBandStepRatio = 2.8f),
				),
			),
		))
		assertTrue(denseBand.edgeBandEdges.size > sparseBand.edgeBandEdges.size,
			"Smaller edgeBandStepRatio should produce denser multi-layer edge bands (${denseBand.edgeBandEdges.size} vs ${sparseBand.edgeBandEdges.size})")

		// 3) Codec merge & validation round-trip for streamline parameters.
		val merged = io.github.psd2live.document.settings.WorkspaceSettingsCodec.mergeFillParameters(
			io.github.psd2live.document.MeshFillParameters(),
			kotlinx.serialization.json.buildJsonObject {
				put("poisson", kotlinx.serialization.json.buildJsonObject { put("edgeRatio", kotlinx.serialization.json.JsonPrimitive(0.75f)) })
				put("streamline", kotlinx.serialization.json.buildJsonObject {
					put("creaseSensitivity", kotlinx.serialization.json.JsonPrimitive(1.6f))
					put("sharpAngle", kotlinx.serialization.json.JsonPrimitive(50f))
					put("edgeBandStepRatio", kotlinx.serialization.json.JsonPrimitive(2.1f))
					put("maxInteriorVertices", kotlinx.serialization.json.JsonPrimitive(3200))
				})
			},
		)
		assertEquals(0.75f, merged.poisson.edgeRatio)
		assertEquals(1.6f, merged.streamline.creaseSensitivity)
		assertEquals(50f, merged.streamline.sharpAngle)
		assertEquals(2.1f, merged.streamline.edgeBandStepRatio)
		assertEquals(3200, merged.streamline.maxInteriorVertices)
	}

	@Test
	fun collinearCreaseGapBridgesIntoUnbrokenStructureChain() {
		// 360x360 dark cloth sheet with two parallel vertical pleats (x=110 and x=250);
		// the left pleat has a brief mid-stroke fade (y in 168..188) that splits hysteresis thresholding.
		// Collinear crease bridging must reconnect the left pleat into one unbroken structureEdges chain
		// without bridging sideways across to the parallel right pleat.
		val w = 360; val h = 360
		val rgba = blankRgba(w, h)
		for (y in 20 until 340) {
			for (x in 20 until 340) {
				val onLeftUpper = abs(x - 110) <= 1 && y in 36..167
				val onLeftLower = abs(x - 110) <= 1 && y in 189..324
				val onLeftFade = abs(x - 110) <= 1 && y in 168..188
				val onRight = abs(x - 250) <= 1 && y in 36..324
				when {
					onLeftUpper || onLeftLower || onRight -> putPixel(rgba, w, x, y, 22, 24, 30, 255)
					onLeftFade -> putPixel(rgba, w, x, y, 52, 54, 62, 255)
					else -> putPixel(rgba, w, x, y, 64, 66, 76, 255)
				}
			}
		}
		val mesh = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(maxEdgeDistance = 6f), unitScale = 1.0f))
		val adj = HashMap<Int, MutableSet<Int>>()
		var i = 0
		while (i + 1 < mesh.structureEdges.size) {
			val u = mesh.structureEdges[i]; val v = mesh.structureEdges[i + 1]
			adj.getOrPut(u) { HashSet() }.add(v)
			adj.getOrPut(v) { HashSet() }.add(u)
			i += 2
		}
		// Find structure vertices on upper (y < 140) and lower (y > 220) halves of the left pleat (x ~ 110).
		val upperLeft = adj.keys.filter { idx -> abs(mesh.positions[idx * 2] - 110f) <= 8f && mesh.positions[idx * 2 + 1] in 50f..140f }
		val lowerLeft = adj.keys.filter { idx -> abs(mesh.positions[idx * 2] - 110f) <= 8f && mesh.positions[idx * 2 + 1] in 220f..310f }
		assertTrue(upperLeft.isNotEmpty() && lowerLeft.isNotEmpty(), "Both halves of left pleat should be extracted")

		// BFS strictly along structureEdges within the left-pleat corridor (x in 92..128) must reach lowerLeft from upperLeft!
		val visited = HashSet<Int>()
		val q = ArrayDeque<Int>()
		for (u in upperLeft) { visited += u; q += u }
		var reachedLower = false
		while (q.isNotEmpty()) {
			val cur = q.removeFirst()
			if (cur in lowerLeft) { reachedLower = true; break }
			for (nb in adj[cur].orEmpty()) {
				if (nb !in visited && abs(mesh.positions[nb * 2] - 110f) <= 18f) {
					visited += nb
					q += nb
				}
			}
		}
		assertTrue(reachedLower, "Left pleat must stay connected across the mid-stroke fade as unbroken structureEdges")

		// Verify no spurious horizontal bridge connects the two parallel pleats (x=110 <-> x=250).
		val crossBridge = (0 until mesh.structureEdges.size step 2).any { k ->
			val x0 = mesh.positions[mesh.structureEdges[k] * 2]
			val x1 = mesh.positions[mesh.structureEdges[k + 1] * 2]
			(x0 < 150f && x1 > 210f) || (x1 < 150f && x0 > 210f)
		}
		assertTrue(!crossBridge, "Parallel pleats must never bridge sideways across each other")
	}
}
