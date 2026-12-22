package io.github.psd2live.format.eval

import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IrNativePrimitivesEvalTest {

	@Test
	fun boneSkinDqsPreservesVolumeAndRestIdentity() {
		val param = Parameter("Angle", "Angle", -180f, 180f, 0f)
		val bone0 = Bone("B0", "Root", restX = 0f, restY = 0f, restAngle = 0f, length = 50f)
		val bone1 = Bone(
			id = "B1",
			name = "Child",
			parent = "B0",
			restX = 50f,
			restY = 0f,
			restAngle = 0f,
			length = 50f,
			pivot = KeyGrid(
				listOf(KeyAxis("Angle", Floats.values(-90f, 0f, 90f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(50f, 0f, -90f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(50f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(2)), Pivot(50f, 0f, 90f, 1f)),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "Limb",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(50f, -10f, 50f, 10f, 100f, 0f),
				uvs = Floats.values(0f, 0f, 0f, 1f, 1f, 0.5f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.5f, 0.5f, 0f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(InfluenceSource.Bone("B1"), Floats.values(0.5f, 0.5f, 1f), InfluenceBlendMode.SKIN_DQS),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(param),
			meshes = listOf(mesh),
			bones = listOf(bone0, bone1),
		)

		// Rest pose is identity.
		val rest = IrDeformationEvaluator.evaluate(ir, mapOf("Angle" to 0f)).worldPositions.getValue("M0")
		assertTrue(abs(rest[0] - 50f) < 1e-4f && abs(rest[1] - 10f) < 1e-4f)
		assertTrue(abs(rest[4] - 100f) < 1e-4f && abs(rest[5] - 0f) < 1e-4f)

		// At 90 degrees, vertex 2 rotates around (50, 0) to (50, 50) in canvas space -> (50, -50) in Y-up world space.
		val bent = IrDeformationEvaluator.evaluate(ir, mapOf("Angle" to 90f)).worldPositions.getValue("M0")
		assertTrue(abs(bent[4] - 50f) < 1e-3f && abs(bent[5] - (-50f)) < 1e-3f)
		// Joint cross-section distance between v0 and v1 stays 20px under DQS (no candy-wrapper collapse).
		val dist = kotlin.math.hypot((bent[2] - bent[0]).toDouble(), (bent[3] - bent[1]).toDouble())
		assertTrue(abs(dist - 20.0) < 0.1, "Expected DQS to preserve 20px joint width, got $dist")
	}

	@Test
	fun weightedSumMultiChannelIntensityAndSurfaceSliceShareBuffer() {
		val pMove = Parameter("Move", "Move", 0f, 1f, 0f)
		val pA = Parameter("GateA", "GateA", 0f, 1f, 1f)
		val pB = Parameter("GateB", "GateB", 0f, 1f, 1f)
		val rot = Deformer.Rotation(
			id = "R0",
			name = "R0",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(20f, 0f, 0f, 1f)),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "Host",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("R0"),
					weights = Floats.values(0.5f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					vertexIndices = Ints.of(intArrayOf(1)),
					intensity = 1f,
					intensityChannels = listOf(
						KeyGrid(
							listOf(KeyAxis("GateA", Floats.values(0f, 1f))),
							listOf(
								KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(1f)),
							),
						),
						KeyGrid(
							listOf(KeyAxis("GateB", Floats.values(0f, 1f))),
							listOf(
								KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(0f)),
								KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(0.5f)),
							),
						),
					),
				),
			),
		)
		val slice = SurfaceSlice(
			id = "S0",
			name = "FrontSlice",
			meshId = "M0",
			indices = Ints.of(intArrayOf(0, 1, 2)),
			drawOrder = 700f,
			opacity = 0.6f,
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(pMove, pA, pB),
			deformers = listOf(rot),
			meshes = listOf(mesh),
			surfaceSlices = listOf(slice),
		).withDerivedRenderRoot()

		// Move=1 shifts R0 by +20x; weight=0.5 * GateA(1.0) * GateB(0.5) = 0.25 -> v1 moves +5x (10 -> 15).
		val geo = IrDeformationEvaluator.evaluate(ir, mapOf("Move" to 1f, "GateA" to 1f, "GateB" to 1f))
		val hostPos = geo.worldPositions.getValue("M0")
		val slicePos = geo.worldPositions.getValue("S0")
		assertSame(hostPos, slicePos, "SurfaceSlice must share host deformed vertex buffer without copy")
		assertTrue(abs(hostPos[2] - 15f) < 1e-4f, "Expected v1.x = 15, got ${hostPos[2]}")
		assertEquals(700f, geo.drawOrder["S0"])
		assertEquals(0.6f, geo.opacity["S0"])
	}

	@Test
	fun parameterNormalizationAndIsolatedPartBlendShapesMatchParitySpec() {
		val pWrap = Parameter("Wrap", "Wrap", 0f, 360f, 0f, repeat = true)
		val pBlend = Parameter("Blend", "Blend", 0f, 1f, 0f, blend = true)
		val rot = Deformer.Rotation(
			id = "R0",
			name = "R0",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Wrap", Floats.values(0f, 180f, 360f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(100f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(2)), Pivot(0f, 0f, 0f, 1f)),
				),
			),
		)
		val part = Part(
			id = "P_Iso",
			name = "Iso",
			children = listOf(ChildRef.MeshRef("M0")),
			groupMode = GroupMode.ISOLATED,
			composite = Composite(opacity = 1f, multiply = Rgb.White, screen = Rgb.Black),
			shapes = listOf(
				BlendBinding(
					parameter = "Blend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, PartShape(500f, 0.4f, Rgb(0.5f, 0.5f, 0.5f), Rgb(0.2f, 0.2f, 0.2f))),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "M0",
			parent = "R0",
			geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.of(intArrayOf(0, 1, 2))),
			offsets = null,
			opacity = 1.5f, // Must clamp to 1.0 even without blend shapes or parent clamping.
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pWrap, pBlend),
			parts = listOf(part),
			rootChildren = listOf(ChildRef.PartRef("P_Iso")),
			deformers = listOf(rot),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		// Wrap=540 wraps to 180 -> x = 100.
		val geo = IrDeformationEvaluator.evaluate(ir, mapOf("Wrap" to 540f, "Blend" to 0.5f))
		assertTrue(abs(geo.worldPositions.getValue("M0")[0] - 100f) < 1e-4f)
		assertEquals(1f, geo.opacity["M0"])
		val iso = geo.partCompositeStates.getValue("P_Iso")
		assertTrue(abs(iso.opacity - 0.7f) < 1e-4f, "Expected isolated part opacity 0.7, got ${iso.opacity}")
		assertTrue(abs(iso.multiplyColor.red - 0.75f) < 1e-4f)
		assertTrue(abs(iso.screenColor.red - 0.1f) < 1e-4f)
	}
}
