/** Verifies manual mesh editing operations, edge role transitions, legality checks, and retriangulation. */
package io.github.psd2live.rig

import io.github.psd2live.rig.edit.*

import io.github.psd2live.rig.model.DrawableMesh
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MeshManualOpsTest {
	/** A 3x3 grid, 10 apart, every cell split along its down-right diagonal; vertex r * 3 + c, UV = position / 20. */
	private fun grid(): DrawableMesh {
		val positions = FloatArray(18) { if (it % 2 == 0) (it / 2 % 3) * 10f else (it / 2 / 3) * 10f }
		val indices = ArrayList<Int>()
		for (r in 0..1) for (c in 0..1) {
			val a = r * 3 + c
			indices += listOf(a, a + 1, a + 4, a, a + 4, a + 3)
		}
		return DrawableMesh(positions, FloatArray(18) { positions[it] / 20f }, indices.toIntArray())
	}

	private fun edges(mesh: DrawableMesh) = MeshTopology.uniqueEdges(mesh.indices).toSet()

	/** Every vertex samples the texel its position maps to, so the picture has not moved. */
	private fun assertAffineUv(mesh: DrawableMesh) {
		for (i in mesh.positions.indices) assertEquals(mesh.positions[i] / 20f, mesh.uvs[i], 1e-5f, "uv $i")
	}

	@Test fun aPointInsideAFaceSplitsItAndKeepsThePicture() {
		val result = assertNotNull(MeshManualOps.addPoints(grid(), listOf(6f to 3f)))
		val mesh = result.edit.newMesh
		assertEquals(10, mesh.vertexCount)
		assertEquals(10, mesh.triangleCount)
		assertTrue(MeshManualOps.isLegal(mesh))
		assertEquals(6f, mesh.positions[18], 1e-5f); assertEquals(3f, mesh.positions[19], 1e-5f)
		assertAffineUv(mesh)
		assertEquals(setOf<MeshElement>(MeshElement.Vertex(9)), result.newElements)
		// The kept vertices keep their index and the new one derives from the old ones by weights summing to one.
		(0 until 9).forEach { assertEquals(VertexSource.FromOld(it), result.edit.vertexSources[it]) }
		val weights = when (val source = result.edit.vertexSources[9]) {
			is VertexSource.WeightedOf -> source.weights.sum()
			is VertexSource.BarycentricOf -> source.wa + source.wb + source.wc
			else -> error("unexpected $source")
		}
		assertEquals(1f, weights, 1e-5f)
	}

	@Test fun aPointOnAnEdgeSplitsTheEdgeAndAPointOutsideGrowsTheOutline() {
		val onEdge = assertNotNull(MeshManualOps.addPoints(grid(), listOf(5f to 0f))).edit.newMesh
		assertEquals(10, onEdge.vertexCount)
		assertEquals(9, onEdge.triangleCount)
		assertFalse(MeshElement.Edge.of(0, 1) in edges(onEdge))
		assertTrue(MeshManualOps.isLegal(onEdge))
		val outside = assertNotNull(MeshManualOps.addPoints(grid(), listOf(26f to 5f))).edit.newMesh
		assertEquals(9, outside.triangleCount)
		assertTrue(9 in MeshManualOps.outlineVertices(outside.indices))
		assertTrue(MeshManualOps.isLegal(outside))
		assertAffineUv(outside)
	}

	@Test fun aStrokeOfPointsIsOneEditAndPointsOnVerticesAreSkipped() {
		assertNull(MeshManualOps.addPoints(grid(), listOf(10f to 10f)))
		val result = assertNotNull(MeshManualOps.addPoints(grid(), listOf(3f to 6f, 10f to 10f, 13f to 16f, 13f to 16f)))
		assertEquals(11, result.edit.newMesh.vertexCount)
		assertEquals(setOf<MeshElement>(MeshElement.Vertex(9), MeshElement.Vertex(10)), result.newElements)
		assertTrue(MeshManualOps.isLegal(result.edit.newMesh))
	}

	@Test fun deletingAnInnerEdgeFlipsItAcrossItsQuad() {
		val mesh = assertNotNull(MeshManualOps.deleteEdges(grid(), setOf(MeshElement.Edge.of(0, 4)))).edit.newMesh
		assertEquals(9, mesh.vertexCount)
		assertEquals(8, mesh.triangleCount)
		assertFalse(MeshElement.Edge.of(0, 4) in edges(mesh))
		assertTrue(MeshElement.Edge.of(1, 3) in edges(mesh))
		assertTrue(MeshManualOps.isLegal(mesh))
	}

	@Test fun anInnerEdgeOfAConcaveQuadIsNotDeleted() {
		// A dart: vertex 3 sits inside the triangle of the other three, so the quad's other diagonal runs outside it.
		val positions = floatArrayOf(0f, 0f, 5f, 8f, 10f, 0f, 5f, 3f)
		val dart = DrawableMesh(positions, positions.copyOf(), intArrayOf(0, 3, 1, 3, 2, 1))
		assertNull(MeshManualOps.deleteEdges(dart, setOf(MeshElement.Edge.of(1, 3))))
	}

	@Test fun deletingAnOutlineEdgeRemovesItsTriangleAndRefusesAPinch() {
		val result = assertNotNull(MeshManualOps.deleteEdges(grid(), setOf(MeshElement.Edge.of(0, 1))))
		assertEquals(7, result.edit.newMesh.triangleCount)
		assertEquals(9, result.edit.newMesh.vertexCount)
		assertTrue(MeshManualOps.isLegal(result.edit.newMesh))
		// Removing the corner's other triangle too leaves vertex 0 unused, and it goes with them.
		val corner = assertNotNull(MeshManualOps.deleteEdges(grid(), setOf(MeshElement.Edge.of(0, 1), MeshElement.Edge.of(0, 3))))
		assertEquals(8, corner.edit.newMesh.vertexCount)
		assertEquals((1 until 9).map { VertexSource.FromOld(it) }, corner.edit.vertexSources)
		// After the top-left triangle goes, the centre is on the outline; taking the bottom-right one too would leave
		// it joining two fans by one point.
		assertNull(MeshManualOps.deleteEdges(grid(), setOf(MeshElement.Edge.of(0, 1), MeshElement.Edge.of(7, 8))))
		assertNull(MeshManualOps.deleteEdges(grid(), setOf(MeshElement.Edge.of(0, 8))))
	}

	@Test fun retriangulatingFlipsSliversAndStopsWhenThereIsNothingLeft() {
		val positions = floatArrayOf(0f, 0f, 10f, -2f, 20f, 0f, 10f, 2f)
		val rhombus = DrawableMesh(positions, FloatArray(8) { positions[it] / 20f }, intArrayOf(0, 1, 2, 0, 2, 3))
		val tidy = assertNotNull(MeshManualOps.retriangulate(rhombus, emptySet())).edit.newMesh
		assertTrue(MeshElement.Edge.of(1, 3) in edges(tidy))
		assertFalse(MeshElement.Edge.of(0, 2) in edges(tidy))
		assertNull(MeshManualOps.retriangulate(tidy, emptySet()))
	}

	@Test fun aFlipThatAKeyformWouldFoldIsNotTaken() {
		// In this keyform vertex 1 swings inside the triangle (0, 4, 3): the quad 0-1-4-3 is concave there.
		val folded = grid().positions.copyOf().also { it[2] = 3f; it[3] = 5f }
		val edge = setOf(MeshElement.Edge.of(0, 4))
		assertNotNull(MeshManualOps.deleteEdges(grid(), edge))
		assertNull(MeshManualOps.deleteEdges(grid(), edge, MeshShapes(forms = listOf(folded))))
		val positions = floatArrayOf(0f, 0f, 10f, -2f, 20f, 0f, 10f, 2f)
		val rhombus = DrawableMesh(positions, FloatArray(8) { positions[it] / 20f }, intArrayOf(0, 1, 2, 0, 2, 3))
		// Vertex 3 drops below the long diagonal in a blend form, so turning it would overlap there.
		val dropped = positions.copyOf().also { it[7] = -1f }
		assertNull(MeshManualOps.retriangulate(rhombus, emptySet(), MeshShapes(forms = listOf(dropped))))
	}

	@Test fun qualityIsJudgedWhereTheMeshShows() {
		val positions = floatArrayOf(0f, 0f, 10f, -2f, 20f, 0f, 10f, 2f)
		val rhombus = DrawableMesh(positions, FloatArray(8) { positions[it] / 20f }, intArrayOf(0, 1, 2, 0, 2, 3))
		// Shown stretched twentyfold vertically (a warp's uneven lattice), the 0-2 diagonal is already the short one.
		val shown = FloatArray(8) { if (it % 2 == 0) positions[it] else positions[it] * 20f }
		assertNull(MeshManualOps.retriangulate(rhombus, emptySet(), MeshShapes(judge = shown)))
		assertNotNull(MeshManualOps.retriangulate(rhombus, emptySet()))
	}

	@Test fun aMeshWoundBothWaysStillFlipsAndKeepsEachWinding() {
		val mixed = grid().let { DrawableMesh(it.positions, it.uvs, it.indices.copyOf().also { indices -> indices[1] = 4; indices[2] = 1 }) }
		val result = assertNotNull(MeshManualOps.deleteEdges(mixed, setOf(MeshElement.Edge.of(0, 4)))).edit.newMesh
		assertTrue(MeshElement.Edge.of(1, 3) in edges(result))
		fun signs(mesh: DrawableMesh) = (0 until mesh.triangleCount).map { t ->
			val (a, b, c) = (0..2).map { mesh.indices[t * 3 + it] }
			val p = mesh.positions
			(p[b * 2] - p[a * 2]) * (p[c * 2 + 1] - p[a * 2 + 1]) - (p[b * 2 + 1] - p[a * 2 + 1]) * (p[c * 2] - p[a * 2]) > 0f
		}
		// The two triangles of the flipped quad keep the windings of the two they replace, wherever they land.
		assertEquals(signs(mixed).sorted(), signs(result).sorted())
	}

	@Test fun legalityAndTheOutline() {
		assertTrue(MeshManualOps.isLegal(grid()))
		assertEquals((0 until 9).toSet() - 4, MeshManualOps.outlineVertices(grid().indices))
		val unused = grid().let { DrawableMesh(it.positions + floatArrayOf(40f, 40f), it.uvs + floatArrayOf(2f, 2f), it.indices) }
		assertFalse(MeshManualOps.isLegal(unused))
		val tripled = grid().let { DrawableMesh(it.positions, it.uvs, it.indices + intArrayOf(0, 4, 2)) }
		assertFalse(MeshManualOps.isLegal(tripled))
	}

	@Test fun untouchedMeshRendersAllEdgesSolidAndDeletingVertexInstantlyCreatesDashedAutomaticCavityEdges() {
		// 1) 5x5 grid: deleting strict-interior vertex 12 exercises MeshRefinementOps.deleteWithFill directly.
		val pos5 = FloatArray(50) { if (it % 2 == 0) (it / 2 % 5) * 10f else (it / 2 / 5) * 10f }
		val idx5 = ArrayList<Int>()
		for (r in 0..3) for (c in 0..3) {
			val a = r * 5 + c
			idx5 += listOf(a, a + 1, a + 6, a, a + 6, a + 5)
		}
		val grid5 = DrawableMesh(pos5, FloatArray(50) { pos5[it] / 40f }, idx5.toIntArray())
		val initialRoles = MeshMeshingOps.classifyEdges(grid5)
		assertTrue(initialRoles.values.none { it == MeshEdgeRole.AUTOMATIC }, "Untouched mesh must never open as dashed")
		assertTrue(initialRoles.values.any { it == MeshEdgeRole.BOUNDARY })
		assertTrue(initialRoles.values.any { it == MeshEdgeRole.SUPPORT })

		val deleted5 = assertNotNull(MeshRefinementOps.deleteWithFill(grid5, setOf(12))).edit.newMesh
		assertTrue(MeshManualOps.isLegal(deleted5))
		assertEquals(24, deleted5.vertexCount)
		assertNotNull(deleted5.meshing)
		val rolesAfterDelete5 = MeshMeshingOps.classifyEdges(deleted5)
		assertTrue(
			rolesAfterDelete5.values.any { it == MeshEdgeRole.AUTOMATIC },
			"Deleting an interior vertex must immediately expose DASHED AUTOMATIC edges across the cavity",
		)
		assertTrue(
			rolesAfterDelete5.values.any { it == MeshEdgeRole.SUPPORT },
			"Untouched regions outside the cavity must remain SOLID SUPPORT",
		)
		assertTrue(
			rolesAfterDelete5.values.any { it == MeshEdgeRole.BOUNDARY },
			"Outer contour edges must stay SOLID BOUNDARY",
		)

		// 2) 3x3 grid: deleting centre vertex 4 (whose fan touches the boundary) via deleteVertices falls back to
		//    deleteVertexFan cleanly, never orphans corners, and immediately exposes DASHED AUTOMATIC fill edges!
		val deleted3 = assertNotNull(io.github.psd2live.core.MeshBoundaryEdits.deleteVertices(grid(), setOf(4))).edit.newMesh
		assertTrue(MeshManualOps.isLegal(deleted3))
		assertEquals(8, deleted3.vertexCount)
		assertTrue(
			MeshMeshingOps.classifyEdges(deleted3).values.any { it == MeshEdgeRole.AUTOMATIC },
			"Deleting a vertex via deleteVertexFan must also immediately expose DASHED AUTOMATIC fill edges",
		)
	}

	@Test fun releaseSolidEdgeTurnsItDashedAndConstrainEdgeLocksDashedBackToSolid() {
		// Even on a concave dart where flipping is geometrically impossible, releasing a solid edge turns it DASHED!
		val positions = floatArrayOf(0f, 0f, 5f, 8f, 10f, 0f, 5f, 3f)
		val dart = DrawableMesh(positions, positions.copyOf(), intArrayOf(0, 3, 1, 3, 2, 1))
		val edge = MeshElement.Edge.of(1, 3)
		assertEquals(MeshEdgeRole.SUPPORT, MeshMeshingOps.classifyEdges(dart)[edge])

		val released = assertNotNull(MeshManualOps.releaseEdges(dart, setOf(edge))).edit.newMesh
		assertEquals(MeshEdgeRole.AUTOMATIC, MeshMeshingOps.classifyEdges(released)[edge])

		// Locking that dashed edge turns it immediately into a SOLID USER edge!
		val locked = assertNotNull(MeshManualOps.constrainEdge(released, 1, 3)).edit.newMesh
		assertEquals(MeshEdgeRole.USER, MeshMeshingOps.classifyEdges(locked)[edge])

		// Deleting a USER edge via deleteEdges releases it cleanly back to DASHED AUTOMATIC!
		val releasedAgain = assertNotNull(MeshManualOps.deleteEdges(locked, setOf(edge))).edit.newMesh
		assertEquals(MeshEdgeRole.AUTOMATIC, MeshMeshingOps.classifyEdges(releasedAgain)[edge])
	}

	@Test fun insertConnectedPointCreatesSolidUserEdgeWithDashedFillAndRefusesCrossingUserEdge() {
		val base = grid()
		// Insert a point inside a face at (6, 3) connected from vertex 0 -> edge (0, 9) is SOLID USER, other spokes DASHED!
		val inserted = assertNotNull(MeshManualOps.insertConnectedPoint(base, 0, 6f, 3f)).edit.newMesh
		assertTrue(MeshManualOps.isLegal(inserted))
		val roles = MeshMeshingOps.classifyEdges(inserted)
		assertEquals(MeshEdgeRole.USER, roles[MeshElement.Edge.of(0, 9)])
		val otherSpokes = roles.entries.filter { (e, _) -> (e.endpointLow == 9 || e.endpointHigh == 9) && e != MeshElement.Edge.of(0, 9) }
		assertTrue(otherSpokes.isNotEmpty() && otherSpokes.all { it.value == MeshEdgeRole.AUTOMATIC })

		// Splitting existing SUPPORT diagonal (0, 4) at (5, 5) from vertex 0 promotes (0, 9) to USER while preserving SUPPORT on (4, 9)!
		val splitSupport = assertNotNull(MeshManualOps.insertConnectedPoint(base, 0, 5f, 5f)).edit.newMesh
		val splitRoles = MeshMeshingOps.classifyEdges(splitSupport)
		assertEquals(MeshEdgeRole.USER, splitRoles[MeshElement.Edge.of(0, 9)])
		assertEquals(MeshEdgeRole.SUPPORT, splitRoles[MeshElement.Edge.of(4, 9)])
		assertEquals(MeshEdgeRole.AUTOMATIC, splitRoles[MeshElement.Edge.of(1, 9)])
		assertEquals(MeshEdgeRole.AUTOMATIC, splitRoles[MeshElement.Edge.of(3, 9)])

		// Build a clean quad with a locked USER diagonal (0, 2); trying to constrain crossing diagonal (1, 3) must fail!
		val quadPos = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f)
		val quad = DrawableMesh(quadPos, quadPos.copyOf(), intArrayOf(0, 1, 2, 0, 2, 3))
		val lockedDiag = assertNotNull(MeshManualOps.constrainEdge(quad, 0, 2)).edit.newMesh
		assertEquals(MeshEdgeRole.USER, MeshMeshingOps.classifyEdges(lockedDiag)[MeshElement.Edge.of(0, 2)])
		assertNull(MeshManualOps.constrainEdge(lockedDiag, 1, 3), "Must refuse crossing an existing USER solid edge")
	}

	@Test fun reconnectTidiesAutomaticEdgesWhilePreservingUserSolidEdges() {
		val positions = floatArrayOf(0f, 0f, 10f, -2f, 20f, 0f, 10f, 2f)
		val rhombus = DrawableMesh(positions, FloatArray(8) { positions[it] / 20f }, intArrayOf(0, 1, 2, 0, 2, 3))
		// Lock long diagonal (0, 2) as a USER edge -> reconnect must preserve it!
		val userLocked = assertNotNull(MeshManualOps.constrainEdge(rhombus, 0, 2)).edit.newMesh
		val reconnectedLocked = MeshManualOps.reconnect(userLocked)?.edit?.newMesh ?: userLocked
		assertEquals(MeshEdgeRole.USER, MeshMeshingOps.classifyEdges(reconnectedLocked)[MeshElement.Edge.of(0, 2)])

		// Without user lock -> reconnect flips (0, 2) to optimal (1, 3) as DASHED AUTOMATIC!
		val reconnectedFree = assertNotNull(MeshManualOps.reconnect(rhombus)).edit.newMesh
		assertEquals(MeshEdgeRole.AUTOMATIC, MeshMeshingOps.classifyEdges(reconnectedFree)[MeshElement.Edge.of(1, 3)])
	}

	@Test fun splittingUserEdgeBoundaryExtensionAndCollinearAutoPromotionPreserveSolidEdges() {
		// 1. Splitting an existing USER solid edge via addPoints must keep BOTH sub-edges as USER (WeightedOf remap).
		val quadPos = floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f)
		val quad = DrawableMesh(quadPos, quadPos.copyOf(), intArrayOf(0, 1, 2, 0, 2, 3))
		val lockedDiag = assertNotNull(MeshManualOps.constrainEdge(quad, 0, 2)).edit.newMesh
		val split = assertNotNull(MeshManualOps.addPoints(lockedDiag, listOf(5f to 5f))).edit.newMesh
		val splitRoles = MeshMeshingOps.classifyEdges(split)
		assertEquals(MeshEdgeRole.USER, splitRoles[MeshElement.Edge.of(0, 4)], "First half of split USER edge must remain USER")
		assertEquals(MeshEdgeRole.USER, splitRoles[MeshElement.Edge.of(2, 4)], "Second half of split USER edge must remain USER")

		// 2. insertConnectedPoint extending outside from a boundary vertex AND splitting an existing USER edge must succeed.
		val ext = assertNotNull(MeshManualOps.insertConnectedPoint(lockedDiag, 0, -4f, 5f)).edit.newMesh
		assertTrue(MeshManualOps.isLegal(ext))
		val splitConnected = assertNotNull(MeshManualOps.insertConnectedPoint(lockedDiag, 0, 5f, 5f)).edit.newMesh
		assertEquals(MeshEdgeRole.USER, MeshMeshingOps.classifyEdges(splitConnected)[MeshElement.Edge.of(0, 4)])

		// 3. connectByFlip along collinear already-existing AUTOMATIC edges must promote both sub-edges to USER.
		val base = grid() // 3x3 grid: vertices 3=(0,5), 4=(5,5), 5=(10,5) are collinear with interior edges (3,4) and (4,5)
		val released = assertNotNull(
			MeshManualOps.releaseEdges(base, setOf(MeshElement.Edge.of(3, 4), MeshElement.Edge.of(4, 5))),
		).edit.newMesh
		val preRoles = MeshMeshingOps.classifyEdges(released)
		assertEquals(MeshEdgeRole.AUTOMATIC, preRoles[MeshElement.Edge.of(3, 4)])
		assertEquals(MeshEdgeRole.AUTOMATIC, preRoles[MeshElement.Edge.of(4, 5)])
		val promoted = assertNotNull(MeshManualOps.constrainEdge(released, 3, 5)).edit.newMesh
		val postRoles = MeshMeshingOps.classifyEdges(promoted)
		assertEquals(MeshEdgeRole.USER, postRoles[MeshElement.Edge.of(3, 4)], "First collinear segment must promote to USER")
		assertEquals(MeshEdgeRole.USER, postRoles[MeshElement.Edge.of(4, 5)], "Second collinear segment must promote to USER")
	}
}
