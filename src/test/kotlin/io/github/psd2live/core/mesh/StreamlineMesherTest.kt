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
		val trp = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(edgeMode = MeshEdgeMode.TRIPLE)))
		assertTrue(trp.indices.isNotEmpty() && trp.middleLoops.isNotEmpty() && trp.innerLoops.isNotEmpty())
		val cover = assertNotNull(AdaptiveMeshGenerator.generate(w, h, rgba, 8, MeshSettings(), coverAllAlpha = true))
		assertTrue(cover.indices.isNotEmpty())
	}
}
