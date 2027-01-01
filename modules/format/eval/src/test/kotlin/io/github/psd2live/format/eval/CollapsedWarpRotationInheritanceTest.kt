/** Verifies that a collapsed zero-area parent warp contributes zero degrees to child rotation and bone frames. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals

class CollapsedWarpRotationInheritanceTest {

	@Test
	fun childRotationUnderCollapsedWarpInheritsZeroAngle() {
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("Collapse", "Collapse", 0f, 1f, 0f)),
			deformers = listOf(
				Deformer.Warp(
					id = "W0",
					name = "W0",
					parent = null,
					part = null,
					rows = 1,
					columns = 1,
					bilinear = true,
					lattice = KeyGrid(
						listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
						listOf(
							KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
							KeyCell(Ints.values(1), LatticePoints(Floats.values(50f, 50f, 50f, 50f, 50f, 50f, 50f, 50f))),
						),
					),
				),
				Deformer.Rotation(
					id = "R0",
					name = "R0",
					parent = "W0",
					part = null,
					baseAngle = 0f,
					pivot = KeyGrid(
						emptyList(),
						listOf(KeyCell(Ints.Empty, Pivot(0.5f, 0.5f, 0f, 1f))),
					),
				),
			),
			meshes = listOf(
				Mesh(
					id = "M0",
					name = "M0",
					parent = "R0",
					geometry = MeshGeometry(
						positions = Floats.values(20f, 0f, 0f, 10f, 0f, 0f),
						uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
						indices = Ints.values(0, 1, 2),
					),
					offsets = null,
				),
			),
		)

		val atCollapsed = IrDeformationEvaluator.evaluate(ir, mapOf("Collapse" to 1f)).worldPositions.getValue("M0")
		// Origin collapses to (50, 50) in canvas space -> (50, -50) world Y-up.
		// With 0 inherited angle: local (20, 0) -> canvas (70, 50) -> world (70, -50).
		// (A spurious +90 deg would map local (20, 0) to canvas (50, 70) -> world (50, -70).)
		assertEquals(70f, atCollapsed[0], 1e-4f)
		assertEquals(-50f, atCollapsed[1], 1e-4f)
		assertEquals(50f, atCollapsed[2], 1e-4f)
		assertEquals(-60f, atCollapsed[3], 1e-4f)
	}

	@Test
	fun childBoneUnderCollapsedWarpInheritsZeroAngle() {
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("Collapse", "Collapse", 0f, 1f, 0f)),
			deformers = listOf(
				Deformer.Warp(
					id = "W0",
					name = "W0",
					parent = null,
					part = null,
					rows = 1,
					columns = 1,
					bilinear = true,
					lattice = KeyGrid(
						listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
						listOf(
							KeyCell(Ints.values(0), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
							KeyCell(Ints.values(1), LatticePoints(Floats.values(50f, 50f, 50f, 50f, 50f, 50f, 50f, 50f))),
						),
					),
				),
			),
			bones = listOf(
				Bone(
					id = "B0",
					name = "B0",
					parent = "W0",
					restX = 0.5f,
					restY = 0.5f,
					restAngle = 0f,
					length = 20f,
				),
			),
			meshes = listOf(
				Mesh(
					id = "M0",
					name = "M0",
					parent = null,
					geometry = MeshGeometry(
						positions = Floats.values(70f, 50f, 50f, 60f, 50f, 50f),
						uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
						indices = Ints.values(0, 1, 2),
					),
					offsets = null,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_LBS),
					),
				),
			),
		)

		// At Collapse=0 bind origin is (50, 50) with 0 deg; at Collapse=1 origin stays (50, 50) with 0 deg.
		// Vertices must stay at rest positions (70, -50) and (50, -60), not rotate by +90 deg.
		val atCollapsed = IrDeformationEvaluator.evaluate(ir, mapOf("Collapse" to 1f)).worldPositions.getValue("M0")
		assertEquals(70f, atCollapsed[0], 1e-4f)
		assertEquals(-50f, atCollapsed[1], 1e-4f)
		assertEquals(50f, atCollapsed[2], 1e-4f)
		assertEquals(-60f, atCollapsed[3], 1e-4f)
	}
}
