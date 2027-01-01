/**
 * Verifies XpbdSolver collider modes including contain, force field, directional
 * one-way barriers, painted collision rules, freehand walls, and open pockets.
 */
package io.github.psd2live.core.sim

import kotlin.test.Test
import kotlin.test.assertTrue

class XpbdColliderModesTest {

	private fun singleParticleSolver(x0: Float, y0: Float, vx0: Float = 0f, vy0: Float = 0f, gravityY: Float = 0f): XpbdSolver {
		val state = SimState(1).apply {
			x[0] = x0; y[0] = y0
			px[0] = x0; py[0] = y0
			vx[0] = vx0; vy[0] = vy0
			invMass[0] = 1f
			damping[0] = 0f
		}
		return XpbdSolver(
			state = state,
			settings = SimSettings(gravityX = 0f, gravityY = gravityY, substeps = 4),
			pinWeight = floatArrayOf(0f),
			goalCompliance = floatArrayOf(Float.POSITIVE_INFINITY),
			stretch = DistanceConstraints.Empty,
			triangles = TriangleConstraints.Empty,
			bends = BendConstraints.Empty,
			welds = WeldConstraints.Empty,
			longRange = LongRangeConstraints.Empty,
		)
	}

	@Test
	fun containModeKeepsParticlesInsideColliderBoundary() {
		val solver = singleParticleSolver(x0 = 0f, y0 = 0f, vx0 = 600f, vy0 = 0f)
		val cage = PlacedCollider(0f, 0f, 0f, 0f, radiusA = 20f, radiusB = 20f, friction = 0f, mode = PlacedCollider.MODE_CONTAIN)
		solver.state.colliders = listOf(cage)
		solver.state.lastColliders = listOf(cage)
		repeat(20) { solver.step(1f / 60f) }
		assertTrue(solver.state.x[0] <= 20.1f, "Expected particle contained within radius 20, got x=${solver.state.x[0]}")
	}

	@Test
	fun forceFieldModeSoftlyRepelsWithoutHardTeleport() {
		val solver = singleParticleSolver(x0 = 24f, y0 = 0f, vx0 = 0f, vy0 = 0f)
		val field = PlacedCollider(0f, 0f, 0f, 0f, radiusA = 20f, radiusB = 20f, friction = 0f, mode = PlacedCollider.MODE_FORCE_FIELD, stiffness = 0.5f)
		solver.state.colliders = listOf(field)
		solver.state.lastColliders = listOf(field)
		solver.step(1f / 60f)
		// Outer halo is 20 * 1.45 = 29; particle at x=24 must be gently pushed outward past 24 without overshooting wildly
		assertTrue(solver.state.x[0] > 24.05f && solver.state.x[0] < 29.5f, "Unexpected force-field x=${solver.state.x[0]}")
	}

	@Test
	fun directionalOneWayBarrierSupportsRightWallAtZeroDegrees() {
		// Right-facing one-way wall at x=0 (normalAngle = 0 deg -> normal = (+1, 0)): stops particles coming from +X moving left.
		val solver = singleParticleSolver(x0 = 25f, y0 = 0f, vx0 = -400f, vy0 = 0f)
		val wall = PlacedCollider(0f, -30f, 0f, 30f, radiusA = 10f, radiusB = 10f, friction = 0f, mode = PlacedCollider.MODE_ONE_WAY_FLOOR, normalAngle = 0f)
		solver.state.colliders = listOf(wall)
		solver.state.lastColliders = listOf(wall)
		repeat(15) { solver.step(1f / 60f) }
		assertTrue(solver.state.x[0] >= 9.9f, "Right-facing one-way wall must stop leftward motion at x>=10, got x=${solver.state.x[0]}")
	}

	@Test
	fun paintedCollisionSupportsOverlapOpeningAndDirectedSkirtEdges() {
		// 1. Particle painted NONE (free overlap / opening) passes straight across a solid capsule obstacle!
		val overlapSolver = singleParticleSolver(x0 = -25f, y0 = 0f, vx0 = 600f, vy0 = 0f)
		overlapSolver.state.collKind[0] = SimState.COLL_NONE
		overlapSolver.state.collWeight[0] = 0f
		val leg = PlacedCollider(0f, -40f, 0f, 40f, radiusA = 12f, radiusB = 12f, friction = 0f)
		overlapSolver.state.colliders = listOf(leg)
		overlapSolver.state.lastColliders = listOf(leg)
		repeat(10) { overlapSolver.step(1f / 60f) }
		assertTrue(overlapSolver.state.x[0] > 15f, "Overlap/opening particle must pass freely over leg, got x=${overlapSolver.state.x[0]}")

		// 2. Particle painted DIRECTED(-1, 0) (left skirt edge) stays outside the left side (x <= -12) of the leg!
		val leftEdgeSolver = singleParticleSolver(x0 = -16f, y0 = 0f, vx0 = 400f, vy0 = 0f)
		leftEdgeSolver.state.collKind[0] = SimState.COLL_DIRECTED
		leftEdgeSolver.state.collWeight[0] = 1f
		leftEdgeSolver.state.collDirX[0] = -1f
		leftEdgeSolver.state.collDirY[0] = 0f
		leftEdgeSolver.state.colliders = listOf(leg)
		leftEdgeSolver.state.lastColliders = listOf(leg)
		repeat(15) { leftEdgeSolver.step(1f / 60f) }
		assertTrue(leftEdgeSolver.state.x[0] <= -11.9f, "Directed left edge must stay at x <= -12, got x=${leftEdgeSolver.state.x[0]}")
	}

	@Test
	fun freehandWallBlocksSolidSegmentsAndLetsParticlesPassOpenings() {
		// Horizontal wall at y=0 with segment 0 (-40..0) SOLID and segment 1 (0..40) OPEN (doorway).
		val wall = PlacedWall(
			points = floatArrayOf(-40f, 0f, 0f, 0f, 40f, 0f),
			openSegments = booleanArrayOf(false, true),
			twoSided = true,
		)
		// Falling onto solid segment 0 at x=-20 -> must stop above y=0
		val blocked = singleParticleSolver(x0 = -20f, y0 = 20f, vy0 = -300f)
		blocked.state.walls = listOf(wall)
		blocked.state.lastWalls = listOf(wall)
		repeat(15) { blocked.step(1f / 60f) }
		assertTrue(blocked.state.y[0] >= 0f, "Solid wall segment must block particle above y=0, got y=${blocked.state.y[0]}")

		// Falling through open segment 1 at x=+20 -> passes freely below y=0
		val passed = singleParticleSolver(x0 = 20f, y0 = 20f, vy0 = -300f)
		passed.state.walls = listOf(wall)
		passed.state.lastWalls = listOf(wall)
		repeat(15) { passed.step(1f / 60f) }
		assertTrue(passed.state.y[0] < -10f, "Open wall segment must let particle pass freely, got y=${passed.state.y[0]}")
	}

	@Test
	fun insideCapsuleWithOpenTopActsAsOpenPocket() {
		// Pocket centered at (0,0), radius 20, inside=true, top arc 45..135 deg open!
		val pocket = PlacedCollider(0f, 0f, 0f, 0f, radiusA = 20f, radiusB = 20f, friction = 0f, openArcStart = 45f, openArcSweep = 90f, inside = true)
		// Moving downward (270 deg, solid bottom) -> contained at y >= -20
		val bottom = singleParticleSolver(x0 = 0f, y0 = 0f, vy0 = -400f)
		bottom.state.colliders = listOf(pocket)
		bottom.state.lastColliders = listOf(pocket)
		repeat(15) { bottom.step(1f / 60f) }
		assertTrue(bottom.state.y[0] >= -20.1f, "Pocket bottom must contain particle, got y=${bottom.state.y[0]}")

		// Moving upward (90 deg, inside open top arc) -> escapes cleanly above y=20!
		val top = singleParticleSolver(x0 = 0f, y0 = 0f, vy0 = 400f)
		top.state.colliders = listOf(pocket)
		top.state.lastColliders = listOf(pocket)
		repeat(15) { top.step(1f / 60f) }
		assertTrue(top.state.y[0] > 30f, "Pocket open top must let particle exit, got y=${top.state.y[0]}")
	}
}
