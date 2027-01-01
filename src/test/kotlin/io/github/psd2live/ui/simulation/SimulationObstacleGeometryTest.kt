/**
 * Verifies `SimulationObstacleGeometry` coordinate round-trips, tapered capsule contours,
 * signed distance, vertex picking, and collider rebinding.
 */
package io.github.psd2live.ui.simulation

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.algorithms.simulation.SimCollider
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SimulationObstacleGeometryTest {
	@Test
	fun worldAndScreenCoordinatesRoundTrip() {
		val viewport = CanvasViewport(scale = 2.5, offsetX = 120.0, offsetY = 340.0, canvasWidth = 512f, canvasHeight = 512f)
		val world = Offset(42.5f, -73.25f)
		val screen = SimulationObstacleGeometry.worldToScreen(world.x, world.y, viewport)
		val back = SimulationObstacleGeometry.screenToWorld(screen, viewport)
		assertEquals(world.x, back.x, 1e-3f)
		assertEquals(world.y, back.y, 1e-3f)
	}

	@Test
	fun taperedCapsuleContourComputesOuterTangentsAndCircleCollapse() {
		val circle = SimulationObstacleGeometry.contour(Offset(10f, 20f), 30f, Offset(15f, 20f), 10f)
		assertIs<SimulationObstacleGeometry.CapsuleContour.Circle>(circle)
		assertEquals(Offset(10f, 20f), circle.center)
		assertEquals(30f, circle.radius, 1e-3f)

		val tapered = SimulationObstacleGeometry.contour(Offset(0f, 0f), 20f, Offset(100f, 0f), 10f)
		assertIs<SimulationObstacleGeometry.CapsuleContour.Tapered>(tapered)
		assertEquals(20f, hypot(tapered.aLeft.x - 0f, tapered.aLeft.y - 0f), 1e-2f)
		assertEquals(20f, hypot(tapered.aRight.x - 0f, tapered.aRight.y - 0f), 1e-2f)
		assertEquals(10f, hypot(tapered.bLeft.x - 100f, tapered.bLeft.y - 0f), 1e-2f)
		assertEquals(10f, hypot(tapered.bRight.x - 100f, tapered.bRight.y - 0f), 1e-2f)
		assertEquals(360f, tapered.arcASweepDeg + tapered.arcBSweepDeg, 1e-2f)
	}

	@Test
	fun signedDistanceDetectsInteriorRimAndExterior() {
		val a = Offset(0f, 0f)
		val b = Offset(100f, 0f)
		// Midpoint has interpolated radius 15.
		assertTrue(SimulationObstacleGeometry.signedDistance(Offset(50f, 10f), a, 20f, b, 10f) < 0f)
		assertEquals(0f, SimulationObstacleGeometry.signedDistance(Offset(50f, 15f), a, 20f, b, 10f), 1e-3f)
		assertTrue(SimulationObstacleGeometry.signedDistance(Offset(50f, 20f), a, 20f, b, 10f) > 0f)
	}

	@Test
	fun pickCandidatePrefersFrontmostContainingMeshAndFallsBackToNearest() {
		val backMesh = DrawableMesh(
			positions = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f),
			uvs = FloatArray(8),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val frontMesh = DrawableMesh(
			positions = floatArrayOf(20f, 20f, 80f, 20f, 80f, 80f, 20f, 80f),
			uvs = FloatArray(8),
			indices = intArrayOf(0, 1, 2, 0, 2, 3),
		)
		val back = Drawable(id = DrawableId("back"), name = "Back", parentDeformerId = null, blendMode = BlendMode.Normal, maskedBy = emptyList(), mesh = backMesh, geometryGrid = null, drawOrder = 100f)
		val front = Drawable(id = DrawableId("front"), name = "Front", parentDeformerId = null, blendMode = BlendMode.Normal, maskedBy = emptyList(), mesh = frontMesh, geometryGrid = null, drawOrder = 500f)
		val geometry = RigDeformedGeometry(
			worldPositions = mapOf(back.id to backMesh.positions, front.id to frontMesh.positions),
			opacity = mapOf(back.id to 1f, front.id to 1f),
			drawOrder = mapOf(back.id to 100f, front.id to 500f),
		)

		val insideBoth = SimulationObstacleGeometry.pickCandidateVertex(listOf(back, front), geometry, 25f, 25f, 40f)
		assertEquals("front" to 0, insideBoth)

		val outsideNearBack = SimulationObstacleGeometry.pickCandidateVertex(listOf(back, front), geometry, -10f, 5f, 30f)
		assertEquals("back" to 0, outsideNearBack)

		val farAway = SimulationObstacleGeometry.pickCandidateVertex(listOf(back, front), geometry, -100f, -100f, 30f)
		assertEquals(null, farAway)
	}

	@Test
	fun defaultColliderAndRebindPreserveSpan() {
		val meshA = floatArrayOf(0f, 0f, 100f, 0f, 100f, 40f, 0f, 40f)
		val created = SimulationObstacleGeometry.defaultColliderForMesh("arm", meshA)
		assertEquals("arm", created.mesh)
		assertTrue(created.radius >= 10f)

		val meshB = floatArrayOf(0f, 0f, 95f, 2f, 95f, 42f, 0f, 42f)
		val geom = RigDeformedGeometry(
			worldPositions = mapOf(DrawableId("arm") to meshA, DrawableId("torso") to meshB),
			opacity = emptyMap(),
			drawOrder = emptyMap(),
		)
		val original = SimCollider("arm", 0, 1, 18f, 12f, 0.3f)
		val rebound = SimulationObstacleGeometry.rebindColliderToMesh(original, "torso", geom)
		assertEquals("torso", rebound.mesh)
		assertEquals(0, rebound.a)
		assertEquals(1, rebound.b)
		assertEquals(18f, rebound.radius)
		assertEquals(12f, rebound.radiusB)
		assertEquals(0.3f, rebound.friction)
		assertNotNull(SimulationObstacleGeometry.nearestVertex(meshB, 50f, 20f))
		assertFalse(abs(rebound.radius - 18f) > 1e-4f)
	}
}
