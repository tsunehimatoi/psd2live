package io.github.psd2live.targets.cubism.internal

import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals

/** SKIN_DQS must normalize the blended scale when a vertex's total bone weight exceeds 1. */
class IrEvalSkinDqsOverweightTest {

	private val positions = floatArrayOf(50f, -10f, 100f, 0f, 30f, 20f)

	private fun bone(id: String) = Bone(
		id = id,
		name = id,
		restX = 50f,
		restY = 0f,
		restAngle = 0f,
		length = 50f,
		pivot = KeyGrid(
			listOf(KeyAxis("Pose", Floats.values(0f, 1f, 2f))),
			listOf(
				KeyCell(Ints.of(intArrayOf(0)), Pivot(50f, 0f, 0f, 1f)),
				KeyCell(Ints.of(intArrayOf(1)), Pivot(50f, 0f, 90f, 1f)),
				KeyCell(Ints.of(intArrayOf(2)), Pivot(50f, 0f, 30f, 2f)),
			),
		),
	)

	private fun rig(weights: List<Float>): RigIR {
		val bones = weights.indices.map { bone("B$it") }
		val influences = weights.mapIndexed { i, w ->
			DeformInfluence(InfluenceSource.Bone("B$i"), Floats.values(w, w, w), InfluenceBlendMode.SKIN_DQS)
		}
		val mesh = Mesh(
			id = "M0",
			name = "M0",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(*positions),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			influences = influences,
		)
		return RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("Pose", "Pose", 0f, 2f, 0f)),
			meshes = listOf(mesh),
			bones = bones,
		)
	}

	private fun eval(ir: RigIR, pose: Float) =
		IrDeformationEvaluator.evaluate(ir, mapOf("Pose" to pose)).worldPositions.getValue("M0")

	@Test
	fun overweightDqsKeepsRestPose() {
		for (weights in listOf(listOf(0.8f, 0.8f), listOf(1f, 0.6f))) {
			val rest = eval(rig(weights), 0f)
			for (v in 0 until 3) {
				// World positions are Y-up.
				assertEquals(positions[v * 2], rest[v * 2], 1e-5f, "x of v$v for $weights")
				assertEquals(-positions[v * 2 + 1], rest[v * 2 + 1], 1e-5f, "y of v$v for $weights")
			}
		}
	}

	@Test
	fun overweightDqsMatchesUnitWeightWhenPosed() {
		val reference = rig(listOf(1f))
		for (weights in listOf(listOf(0.8f, 0.8f), listOf(1f, 0.6f))) {
			val ir = rig(weights)
			for (pose in listOf(1f, 2f, 1.5f)) {
				val expected = eval(reference, pose)
				val actual = eval(ir, pose)
				for (i in expected.indices) {
					assertEquals(expected[i], actual[i], 1e-4f, "component $i at pose $pose for $weights")
				}
			}
		}
		// Pose=1: 90 degrees around (50, 0): (100, 0) -> (50, 50) canvas -> (50, -50) world.
		val bent = eval(rig(listOf(0.8f, 0.8f)), 1f)
		assertEquals(50f, bent[2], 1e-3f)
		assertEquals(-50f, bent[3], 1e-3f)
	}
}
