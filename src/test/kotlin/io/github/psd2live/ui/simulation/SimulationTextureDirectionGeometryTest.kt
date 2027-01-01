/**
 * Verifies `SimulationTextureDirectionGeometry` axis solving, brush sweeping, uniform fill,
 * topology checks, and triangle/mesh budget enforcement.
 */
package io.github.psd2live.ui.simulation

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimTriangleDirection
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.github.psd2live.rig.model.RigIrMapper

class SimulationTextureDirectionGeometryTest {
	@Test
	fun solveAndReconstructTriangleAxisIsUnorientedAndExact() {
		// Right triangle: A=(0,0), B=(20,0), C=(0,40)
		val positions = floatArrayOf(0f, 0f, 20f, 0f, 0f, 40f)
		val d1 = assertNotNull(SimulationTextureDirectionGeometry.solveTriangleDirection(positions, 0, 0, 1, 2, 10f, 10f))
		val d2 = assertNotNull(SimulationTextureDirectionGeometry.solveTriangleDirection(positions, 0, 0, 1, 2, -25f, -25f))
		assertEquals(d1, d2, "opposite and scaled displacements produce identical canonical unoriented axis")

		val axis = assertNotNull(SimulationTextureDirectionGeometry.worldAxis(positions, 0, 1, 2, d1))
		val expected = kotlin.math.sqrt(0.5f)
		assertEquals(expected, abs(axis.x), 1e-3f)
		assertEquals(expected, abs(axis.y), 1e-3f)
		assertTrue(axis.x * axis.y > 0f, "diagonal axis keeps +45 deg slope")

		// Degenerate zero-area triangle returns null.
		val collinear = floatArrayOf(0f, 0f, 10f, 0f, 20f, 0f)
		assertNull(SimulationTextureDirectionGeometry.solveTriangleDirection(collinear, 0, 0, 1, 2, 1f, 0f))
	}

	@Test
	fun touchedTrianglesSweepsAlongBrushSegment() {
		// Two triangles spanning [0,100]x[0,100]
		val positions = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
		val indices = intArrayOf(0, 1, 2, 0, 2, 3)
		val hitBottom = SimulationTextureDirectionGeometry.touchedTriangles(positions, indices, Offset(60f, 20f), Offset(80f, 25f), 10f)
		assertEquals(listOf(0), hitBottom)
		val hitBoth = SimulationTextureDirectionGeometry.touchedTriangles(positions, indices, Offset(10f, 80f), Offset(90f, 20f), 25f)
		assertEquals(listOf(0, 1), hitBoth)
	}

	@Test
	fun fillUniformAndTopologyCheckWork() {
		val mesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 50f, 0f, 50f, 50f, 0f, 50f),
			uvs = FloatArray(8),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val filled = assertNotNull(SimulationTextureDirectionGeometry.fillUniform(mesh, mesh.positions, 1f, 0f))
		assertEquals(2, filled.size)
		val topo = SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh))
		val field = SimMeshTextureDirections("cloth", topo, filled.values.toList())
		assertTrue(SimulationTextureDirectionGeometry.topologyMatches(field, mesh))

		val remeshed = DrawableMesh(
			positions = mesh.positions,
			uvs = mesh.uvs,
			indices = intArrayOf(0, 1, 3, 1, 2, 3),
		)
		assertFalse(SimulationTextureDirectionGeometry.topologyMatches(field, remeshed))
	}

	@Test
	fun fullMeshFillStopsAtTheTriangleBudget() {
		val positions = floatArrayOf(0f, 0f, 4f, 0f, 0f, 4f)
		fun fill(count: Int): Map<Int, SimTriangleDirection>? {
			val mesh = DrawableMesh(positions, FloatArray(positions.size), IntArray(count * 3) { it % 3 })
			return SimulationTextureDirectionGeometry.fillUniform(mesh, positions, 1f, 0f)
		}
		val limit = SimTextureDirections.MAX_TRIANGLES
		assertEquals(limit, assertNotNull(fill(limit)).size)
		assertNull(fill(limit + 1))
	}

	@Test
	fun brushAndFillPatchesCountTheirReplacementsAndPreviouslySavedMeshes() {
		val topology = "v1:" + "a".repeat(64)
		val triangleLimit = SimTextureDirections.MAX_TRIANGLES
		val old = SimMeshTextureDirections("old", topology, List(triangleLimit) { SimTriangleDirection(it, 1f, 0f) })
		assertFalse(SimulationTextureDirectionGeometry.patchFits(listOf(old), mapOf("new" to 1)))
		assertTrue(SimulationTextureDirectionGeometry.patchFits(listOf(old), mapOf("old" to 0, "new" to triangleLimit)))
		assertFalse(SimulationTextureDirectionGeometry.patchFits(listOf(old), mapOf("old" to triangleLimit + 1)))

		val meshLimit = SimTextureDirections.MAX_MESHES
		val saved = List(meshLimit) { index ->
			SimMeshTextureDirections("mesh-$index", topology, listOf(SimTriangleDirection(0, 1f, 0f)))
		}
		assertFalse(SimulationTextureDirectionGeometry.patchFits(saved, mapOf("new" to 1)))
		assertTrue(SimulationTextureDirectionGeometry.patchFits(saved, mapOf("mesh-0" to 0, "new" to 1)))
	}
}
