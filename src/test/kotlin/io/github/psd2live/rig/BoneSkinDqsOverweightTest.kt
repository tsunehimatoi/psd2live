package io.github.psd2live.rig

import io.github.psd2live.rig.eval.CpuDeformationEvaluator
import io.github.psd2live.rig.model.*
import kotlin.test.Test
import kotlin.test.assertEquals

/** SKIN_DQS must normalize the blended scale when a vertex's total bone weight exceeds 1. */
class BoneSkinDqsOverweightTest {
	private val evaluator = CpuDeformationEvaluator()
	private val paramPose = ParameterId("ParamPose")
	private val meshId = DrawableId("mesh_dqs")
	private val positions = floatArrayOf(50f, -10f, 100f, 0f, 30f, 20f)

	private fun bone(id: BoneId) = Bone(
		id = id,
		name = id.raw,
		restX = 50f,
		restY = 0f,
		restAngle = 0f,
		length = 50f,
		geometryGrid = KeyformGrid(
			axes = listOf(KeyformAxis(paramPose, floatArrayOf(0f, 1f, 2f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), RotationPivotForm(50f, 0f, 0f, 1f)),
				KeyformCell(intArrayOf(1), RotationPivotForm(50f, 0f, 90f, 1f)),
				KeyformCell(intArrayOf(2), RotationPivotForm(50f, 0f, 30f, 2f)),
			),
		),
	)

	private fun model(weights: List<Float>): PuppetModel {
		val boneIds = weights.indices.map { BoneId("bone_$it") }
		return PuppetModel(
			parameters = listOf(Parameter(paramPose, "Pose", 0f, 2f, 0f)),
			parts = emptyList(),
			deformers = emptyList(),
			bones = boneIds.map { bone(it) },
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "Mesh",
					parentDeformerId = null,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(positions.copyOf(), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2)),
					geometryGrid = null,
					influences = weights.mapIndexed { i, w ->
						DeformInfluence(InfluenceSource.Bone(boneIds[i]), floatArrayOf(w, w, w), InfluenceBlendMode.SKIN_DQS)
					},
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)
	}

	private fun eval(model: PuppetModel, pose: Float) =
		evaluator.evaluate(model, mapOf(paramPose to pose)).worldPositions.getValue(meshId)

	@Test
	fun overweightDqsKeepsRestPose() {
		for (weights in listOf(listOf(0.8f, 0.8f), listOf(1f, 0.6f))) {
			val rest = eval(model(weights), 0f)
			for (v in 0 until 3) {
				// World positions are Y-up.
				assertEquals(positions[v * 2], rest[v * 2], 1e-5f, "x of v$v for $weights")
				assertEquals(-positions[v * 2 + 1], rest[v * 2 + 1], 1e-5f, "y of v$v for $weights")
			}
		}
	}

	@Test
	fun overweightDqsMatchesUnitWeightWhenPosed() {
		val reference = model(listOf(1f))
		for (weights in listOf(listOf(0.8f, 0.8f), listOf(1f, 0.6f))) {
			val m = model(weights)
			for (pose in listOf(1f, 2f, 1.5f)) {
				val expected = eval(reference, pose)
				val actual = eval(m, pose)
				for (i in expected.indices) {
					assertEquals(expected[i], actual[i], 1e-4f, "component $i at pose $pose for $weights")
				}
			}
		}
		// Pose=1: 90 degrees around (50, 0): (100, 0) -> (50, 50) canvas -> (50, -50) world.
		val bent = eval(model(listOf(0.8f, 0.8f)), 1f)
		assertEquals(50f, bent[2], 1e-3f)
		assertEquals(-50f, bent[3], 1e-3f)
	}
}
