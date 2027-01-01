/** Verifies bone skinning (LBS/DQS), weighted-sum multi-source blending, surface slices, and parameter normalization. */
package io.github.psd2live.rig

import io.github.psd2live.rig.eval.CpuDeformationEvaluator
import io.github.psd2live.rig.eval.renderOrder
import io.github.psd2live.rig.model.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DeformPrimitivesEvalTest {
	private val evaluator = CpuDeformationEvaluator()

	@Test
	fun boneLbsAndDqsPreserveRestPoseAndRotateCleanly() {
		val paramAngle = ParameterId("ParamBoneA")
		val boneId = BoneId("bone_arm")
		val meshId = DrawableId("mesh_arm")

		val bone = Bone(
			id = boneId,
			name = "Arm",
			restX = 100f,
			restY = 50f,
			restAngle = 0f,
			length = 40f,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(paramAngle, floatArrayOf(-90f, 0f, 90f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(100f, 50f, -90f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(100f, 50f, 0f, 1f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(100f, 50f, 90f, 1f)),
				),
			),
		)

		val positions = floatArrayOf(100f, 50f, 100f, 10f) // pivot and 40px up (-Y)
		val uvs = floatArrayOf(0f, 0f, 1f, 1f)
		val indices = intArrayOf()

		fun buildModel(mode: InfluenceBlendMode) = PuppetModel(
			parameters = listOf(Parameter(paramAngle, "Arm Angle", -90f, 90f, 0f)),
			parts = emptyList(),
			deformers = emptyList(),
			bones = listOf(bone),
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "Arm",
					parentDeformerId = null,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(positions.copyOf(), uvs, indices),
					geometryGrid = null,
					influences = listOf(
						DeformInfluence(
							source = InfluenceSource.Bone(boneId),
							weights = floatArrayOf(1f, 1f),
							blendMode = mode,
						),
					),
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		for (mode in listOf(InfluenceBlendMode.SKIN_LBS, InfluenceBlendMode.SKIN_DQS)) {
			val model = buildModel(mode)
			// Rest pose: T_posed * T_bind^-1 == I
			val rest = evaluator.evaluate(model, mapOf(paramAngle to 0f)).worldPositions.getValue(meshId)
			assertEquals(100f, rest[0], 1e-4f)
			assertEquals(-50f, rest[1], 1e-4f)
			assertEquals(100f, rest[2], 1e-4f)
			assertEquals(-10f, rest[3], 1e-4f)

			// 90° clockwise rotation around (100, 50): (100, 10) -> (140, 50), Y-flipped -> (140, -50)
			val posed = evaluator.evaluate(model, mapOf(paramAngle to 90f)).worldPositions.getValue(meshId)
			assertEquals(100f, posed[0], 1e-3f)
			assertEquals(-50f, posed[1], 1e-3f)
			assertEquals(140f, posed[2], 1e-3f)
			assertEquals(-50f, posed[3], 1e-3f)
		}
	}

	@Test
	fun dqsPreservesRadiusAtBentTwoBoneJoint() {
		val paramBend = ParameterId("ParamBend")
		val rootBone = BoneId("bone_upper")
		val childBone = BoneId("bone_lower")
		val meshId = DrawableId("mesh_limb")

		val upper = Bone(id = rootBone, name = "Upper", restX = 0f, restY = 0f, length = 50f)
		val lower = Bone(
			id = childBone,
			name = "Lower",
			parent = rootBone.raw,
			restX = 0f,
			restY = 50f,
			length = 50f,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(paramBend, floatArrayOf(0f, 180f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 50f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(0f, 50f, 180f, 1f)),
				),
			),
		)

		// Joint vertex offset by 10px laterally from joint pivot (0, 50), weighted 0.5 / 0.5
		val positions = floatArrayOf(10f, 50f)
		val modelDqs = PuppetModel(
			parameters = listOf(Parameter(paramBend, "Bend", 0f, 180f, 0f)),
			parts = emptyList(),
			deformers = emptyList(),
			bones = listOf(upper, lower),
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "Limb",
					parentDeformerId = null,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(positions, floatArrayOf(0f, 0f), intArrayOf()),
					geometryGrid = null,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone(rootBone), floatArrayOf(0.5f), InfluenceBlendMode.SKIN_DQS),
						DeformInfluence(InfluenceSource.Bone(childBone), floatArrayOf(0.5f), InfluenceBlendMode.SKIN_DQS),
					),
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		// At 180° bend: LBS collapses (10,50) to (0,50) [radius 0], while DQS rotates by 90° keeping radius 10!
		val dqsPos = evaluator.evaluate(modelDqs, mapOf(paramBend to 180f)).worldPositions.getValue(meshId)
		val distFromPivot = hypot(dqsPos[0] - 0f, dqsPos[1] - (-50f))
		assertEquals(10f, distFromPivot, 1e-3f)
	}

	@Test
	fun weightedSumMultiSourceWithIntensityProductAndSparseVertices() {
		val paramX = ParameterId("ParamX")
		val paramI1 = ParameterId("ParamI1")
		val paramI2 = ParameterId("ParamI2")
		val defA = DeformerId("def_a")
		val defB = DeformerId("def_b")
		val meshId = DrawableId("mesh_seam")

		val rotA = Deformer.Rotation(
			id = defA, name = "A", parent = null, partId = null, baseAngle = 0f,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(paramX, floatArrayOf(0f, 1f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 0f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(10f, 0f, 0f, 1f)),
				),
			),
		)
		val rotB = Deformer.Rotation(
			id = defB, name = "B", parent = null, partId = null, baseAngle = 0f,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(paramX, floatArrayOf(0f, 1f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(0f, 0f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(30f, 0f, 0f, 1f)),
				),
			),
		)

		val trackI1 = KeyformGrid<ChannelValue>(
			axes = listOf(KeyformAxis(paramI1, floatArrayOf(0f, 1f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), ChannelValue.Scalar(0f)),
				KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f)),
			),
		)
		val trackI2 = KeyformGrid<ChannelValue>(
			axes = listOf(KeyformAxis(paramI2, floatArrayOf(0f, 1f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), ChannelValue.Scalar(0f)),
				KeyformCell(intArrayOf(1), ChannelValue.Scalar(1f)),
			),
		)

		val model = PuppetModel(
			parameters = listOf(
				Parameter(paramX, "X", 0f, 1f, 0f),
				Parameter(paramI1, "I1", 0f, 1f, 1f),
				Parameter(paramI2, "I2", 0f, 1f, 1f),
			),
			parts = emptyList(),
			deformers = listOf(rotA, rotB),
			drawables = listOf(
				Drawable(
					id = meshId, name = "Seam", parentDeformerId = defA,
					blendMode = BlendMode.Normal, maskedBy = emptyList(),
					mesh = DrawableMesh(floatArrayOf(0f, 0f, 5f, 0f), floatArrayOf(0f, 0f, 1f, 0f), intArrayOf()),
					geometryGrid = null,
					influences = listOf(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(defB),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = intArrayOf(1),
							weights = floatArrayOf(0.5f),
							intensity = 1f,
							intensityChannels = listOf(trackI1, trackI2),
							sourceRestPositions = floatArrayOf(5f, 0f),
						),
					),
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		// At X=1, I1=0.5, I2=0.5: phi = 0.25, alpha = 0.5 * 0.25 = 0.125
		// v0 unaffected: P_self = (10, 0)
		// v1: P_self = (15, 0), F_B = (35, 0) -> P' = 15 + 0.125 * (35 - 15) = 17.5
		val pos = evaluator.evaluate(model, mapOf(paramX to 1f, paramI1 to 0.5f, paramI2 to 0.5f)).worldPositions.getValue(meshId)
		assertEquals(10f, pos[0], 1e-4f)
		assertEquals(17.5f, pos[2], 1e-4f)
	}

	@Test
	fun surfaceSlicesShareDeformedVerticesWithIndependentDrawOrderAndRoundTripIr() {
		val hostId = DrawableId("hair_host")
		val backSliceId = DrawableId("hair_back")
		val frontSliceId = DrawableId("hair_front")

		val backSlice = SurfaceSlice(
			id = backSliceId,
			name = "Hair Back",
			meshId = hostId,
			indices = intArrayOf(0, 1, 2),
			drawOrder = 300f,
			opacity = 0.8f,
		)
		val frontSlice = SurfaceSlice(
			id = frontSliceId,
			name = "Hair Front",
			meshId = hostId,
			indices = intArrayOf(1, 2, 3),
			drawOrder = 700f,
			opacity = 0.9f,
		)

		val model = PuppetModel(
			parameters = emptyList(),
			parts = emptyList(),
			deformers = emptyList(),
			drawables = listOf(
				Drawable(
					id = hostId, name = "Hair", parentDeformerId = null,
					blendMode = BlendMode.Normal, maskedBy = emptyList(),
					mesh = DrawableMesh(
						floatArrayOf(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f),
						floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
						intArrayOf(0, 1, 2, 1, 2, 3),
					),
					geometryGrid = null,
				),
			),
			surfaceSlices = listOf(backSlice, frontSlice),
			rootChildren = listOf(OrgChild.Drawable(backSliceId), OrgChild.Drawable(frontSliceId)),
			rootPartId = null,
			renderRoot = RenderGroup(
				partId = null,
				drawOrder = DEFAULT_DRAW_ORDER,
				children = listOf(RenderDrawable(frontSliceId), RenderDrawable(backSliceId)),
			),
		)

		val eval = evaluator.evaluate(model, emptyMap())
		// Shared FloatArray reference — zero duplicate vertex deformation!
		assertSame(eval.worldPositions.getValue(hostId), eval.worldPositions.getValue(backSliceId))
		assertSame(eval.worldPositions.getValue(hostId), eval.worldPositions.getValue(frontSliceId))
		assertEquals(0.8f, eval.opacity.getValue(backSliceId), 1e-5f)
		assertEquals(0.9f, eval.opacity.getValue(frontSliceId), 1e-5f)

		val order = renderOrder(model.renderRoot, eval.drawOrder)
		assertEquals(listOf(backSliceId, frontSliceId), order)

		// Lossless RigIrMapper round-trip
		val ir = RigIrMapper.toIr(model)
		val restored = RigIrMapper.fromIr(ir)
		assertEquals(model.surfaceSlices.size, restored.surfaceSlices.size)
		assertEquals(backSliceId, restored.surfaceSlices[0].id)
		assertEquals(frontSliceId, restored.surfaceSlices[1].id)
	}

	@Test
	fun parameterNormalizationWrapsRepeatAndClampsNonRepeat() {
		val pClamp = ParameterId("ParamClamp")
		val pRepeat = ParameterId("ParamRepeat")
		val defId = DeformerId("def_norm")
		val meshId = DrawableId("mesh_norm")

		val model = PuppetModel(
			parameters = listOf(
				Parameter(pClamp, "Clamp", -10f, 10f, 0f, repeat = false),
				Parameter(pRepeat, "Repeat", 0f, 10f, 0f, repeat = true),
			),
			parts = emptyList(),
			deformers = listOf(
				Deformer.Rotation(
					id = defId, name = "D", parent = null, partId = null, baseAngle = 0f,
					geometryGrid = KeyformGrid(
						axes = listOf(
							KeyformAxis(pClamp, floatArrayOf(-10f, 10f)),
							KeyformAxis(pRepeat, floatArrayOf(0f, 10f)),
						),
						cells = listOf(
							KeyformCell(intArrayOf(0, 0), RotationPivotForm(-10f, 0f, 0f, 1f)),
							KeyformCell(intArrayOf(0, 1), RotationPivotForm(-10f, 10f, 0f, 1f)),
							KeyformCell(intArrayOf(1, 0), RotationPivotForm(10f, 0f, 0f, 1f)),
							KeyformCell(intArrayOf(1, 1), RotationPivotForm(10f, 10f, 0f, 1f)),
						),
					),
				),
			),
			drawables = listOf(
				Drawable(
					id = meshId, name = "M", parentDeformerId = defId,
					blendMode = BlendMode.Normal, maskedBy = emptyList(),
					mesh = DrawableMesh(floatArrayOf(0f, 0f), floatArrayOf(0f, 0f), intArrayOf()),
					geometryGrid = null,
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		// pClamp = 999 clamps to 10; pRepeat = 12.5 wraps to 2.5
		val pos = evaluator.evaluate(model, mapOf(pClamp to 999f, pRepeat to 12.5f)).worldPositions.getValue(meshId)
		assertEquals(10f, pos[0], 1e-4f)
		assertEquals(-2.5f, pos[1], 1e-4f)
		assertTrue(abs(pos[0] - 10f) < 1e-4f)
	}

	@Test
	fun dqsNormalizesScaleWhenTotalBoneWeightExceedsOne() {
		val paramPose = ParameterId("ParamDqsOverweight")
		val boneA = BoneId("bone_a")
		val boneB = BoneId("bone_b")
		val meshId = DrawableId("mesh_overweight")

		fun scaledBone(id: BoneId) = Bone(
			id = id,
			name = id.raw,
			restX = 60f,
			restY = 20f,
			length = 40f,
			geometryGrid = KeyformGrid(
				axes = listOf(KeyformAxis(paramPose, floatArrayOf(0f, 1f, 2f))),
				cells = listOf(
					KeyformCell(intArrayOf(0), RotationPivotForm(60f, 20f, 0f, 1f)),
					KeyformCell(intArrayOf(1), RotationPivotForm(60f, 20f, 90f, 1.5f)),
					KeyformCell(intArrayOf(2), RotationPivotForm(60f, 20f, 30f, 2f)),
				),
			),
		)

		val basePositions = floatArrayOf(100f, 20f, 60f, -20f)
		fun modelWithWeights(weightsA: Float, weightsB: Float) = PuppetModel(
			parameters = listOf(Parameter(paramPose, "Pose", 0f, 2f, 0f)),
			parts = emptyList(),
			deformers = emptyList(),
			bones = listOf(scaledBone(boneA), scaledBone(boneB)),
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "Mesh",
					parentDeformerId = null,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(basePositions.copyOf(), floatArrayOf(0f, 0f, 1f, 1f), intArrayOf()),
					geometryGrid = null,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone(boneA), floatArrayOf(weightsA, weightsA), InfluenceBlendMode.SKIN_DQS),
						DeformInfluence(InfluenceSource.Bone(boneB), floatArrayOf(weightsB, weightsB), InfluenceBlendMode.SKIN_DQS),
					),
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		val unitModel = modelWithWeights(1f, 0f)
		for ((wA, wB) in listOf(0.8f to 0.8f, 1f to 0.6f)) {
			val overweightModel = modelWithWeights(wA, wB)
			val restOverweight = evaluator.evaluate(overweightModel, mapOf(paramPose to 0f)).worldPositions.getValue(meshId)
			assertEquals(100f, restOverweight[0], 1e-4f)
			assertEquals(-20f, restOverweight[1], 1e-4f)
			assertEquals(60f, restOverweight[2], 1e-4f)
			assertEquals(20f, restOverweight[3], 1e-4f)

			for (pose in listOf(1f, 1.5f, 2f)) {
				val posedUnit = evaluator.evaluate(unitModel, mapOf(paramPose to pose)).worldPositions.getValue(meshId)
				val posedOverweight = evaluator.evaluate(overweightModel, mapOf(paramPose to pose)).worldPositions.getValue(meshId)
				for (i in posedUnit.indices) {
					assertEquals(posedUnit[i], posedOverweight[i], 1e-4f, "Overweight DQS ($wA,$wB) at pose $pose mismatch at $i")
				}
			}
		}
	}
}
