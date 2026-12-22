package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals

class RigIrBinaryNativePrimitivesTest {

	@Test
	fun roundTripsBonesInfluencesSurfaceSlicesAndPhysicsForces() {
		val param = Parameter("P_Bend", "Bend", -1f, 1f, 0f)
		val paramInt = Parameter("P_Int", "Intensity", 0f, 1f, 1f)
		val bone = Bone(
			id = "Bone_Arm",
			name = "Arm",
			parent = null,
			part = "Part_Arm",
			restX = 10f,
			restY = 20f,
			restAngle = 15f,
			length = 80f,
			pivot = KeyGrid(
				listOf(KeyAxis("P_Bend", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(10f, 20f, -30f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(10f, 20f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(2)), Pivot(10f, 20f, 30f, 1f)),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "P_Int",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, PivotShape(12f, 22f, 5f, 1.1f, false, false, 1f, Rgb.White, Rgb.Black)),
				),
			),
			flipX = false,
			flipY = true,
		)
		val infBone = DeformInfluence(
			source = InfluenceSource.Bone("Bone_Arm"),
			weights = Floats.values(1f, 0.5f, 0f),
			blendMode = InfluenceBlendMode.SKIN_DQS,
			intensity = 0.9f,
			id = "inf_arm",
			groupId = "grp_arm",
			order = 1,
		)
		val infChain = DeformInfluence(
			source = InfluenceSource.DeformerChain(null),
			weights = Floats.values(0.75f),
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			vertexIndices = Ints.of(intArrayOf(1)),
			intensity = 1f,
			intensityChannels = listOf(
				KeyGrid(
					listOf(KeyAxis("P_Int", Floats.values(0f, 1f))),
					listOf(
						KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(0f)),
						KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(1f)),
					),
				),
			),
			sourceRestPositions = Floats.values(50f, 60f),
			localOffsets = KeyGrid(
				listOf(KeyAxis("P_Bend", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.of(intArrayOf(1)), MeshOffsets(Floats.values(4f, -2f))),
				),
			),
			id = "inf_seam",
			order = 2,
		)
		val mesh = Mesh(
			id = "Mesh_Arm",
			name = "ArmMesh",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			influences = listOf(infBone, infChain),
		)
		val slice = SurfaceSlice(
			id = "Slice_ArmFront",
			name = "ArmFront",
			meshId = "Mesh_Arm",
			indices = Ints.of(intArrayOf(0, 1, 2)),
			uvs = Floats.values(0f, 0f, 0.5f, 0f, 0f, 0.5f),
			part = "Part_Arm",
			drawOrder = 520f,
			opacity = 0.85f,
			multiply = Rgb(0.9f, 0.8f, 0.7f),
			screen = Rgb(0.1f, 0.2f, 0.3f),
			shapes = listOf(
				BlendBinding(
					parameter = "P_Int",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, PartShape(530f, 0.5f, Rgb.White, Rgb.Black)),
				),
			),
			userData = "front",
		)
		val ir = RigIR(
			canvas = Canvas(256f, 256f),
			parameters = listOf(param, paramInt),
			parts = listOf(Part("Part_Arm", "Arm", listOf(ChildRef.MeshRef("Mesh_Arm"), ChildRef.MeshRef("Slice_ArmFront")))),
			rootChildren = listOf(ChildRef.PartRef("Part_Arm")),
			meshes = listOf(mesh),
			renderRoot = RenderGroup(null, 500, listOf(RenderMesh("Mesh_Arm"), RenderMesh("Slice_ArmFront"))),
			physics = Physics(
				fps = 60f,
				gravityX = 0.25f,
				gravityY = -0.75f,
				windX = 1.5f,
				windY = -0.5f,
			),
			bones = listOf(bone),
			surfaceSlices = listOf(slice),
		)

		val encoded = RigIrBinary.encode(ir)
		val decoded = RigIrBinary.decode(encoded)
		assertEquals(ir, decoded)

		val split = RigIrObjects.split(ir)
		val joined = RigIrObjects.join(split)
		assertEquals(ir, joined)
	}
}
