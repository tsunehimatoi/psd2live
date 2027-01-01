/** Verifies evaluation of DQS bone skinning, weighted-sum influences, surface slices, isolated parts, and glues. */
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

	@Test
	fun legacyRigIrGluesLiftChainDynamicIntensityAndSelfMesh() {
		val pMove = Parameter("Move", "Move", 0f, 1f, 0f)
		val pGate = Parameter("Gate", "Gate", 0f, 1f, 1f)
		val rotB = Deformer.Rotation(
			id = "R_B",
			name = "R_B",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.of(intArrayOf(1)), Pivot(40f, 0f, 0f, 1f)),
				),
			),
		)
		val meshA = Mesh(
			id = "A",
			name = "A",
			parent = null,
			geometry = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.of(intArrayOf(0, 1, 2))),
			offsets = null,
		)
		val meshB = Mesh(
			id = "B",
			name = "B",
			parent = "R_B",
			geometry = MeshGeometry(Floats.values(20f, 0f, 30f, 0f, 20f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.of(intArrayOf(0, 1, 2))),
			offsets = null,
		)
		val meshC = Mesh(
			id = "C",
			name = "C",
			parent = null,
			geometry = MeshGeometry(Floats.values(40f, 0f, 50f, 0f, 40f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.of(intArrayOf(0, 1, 2))),
			offsets = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.of(intArrayOf(1)), MeshOffsets(Floats.values(0f, 20f, 10f, 0f, 0f, 0f))),
				),
			),
		)
		val gateTrack = KeyGrid<ChannelValue>(
			listOf(KeyAxis("Gate", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(0f)),
				KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(1f)),
			),
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(pMove, pGate),
			deformers = listOf(rotB),
			meshes = listOf(meshA, meshB, meshC),
			glues = listOf(
				Glue("G0", "A", "B", listOf(GluePair(0, 0, 0.3f, 0.5f)), intensity = 0.25f, channels = mapOf(Channel.GLUE_INTENSITY to gateTrack)),
				Glue("G1", "B", "C", listOf(GluePair(0, 0, 0.4f, 0.6f)), intensity = 0.8f),
				Glue("G2", "C", "C", listOf(GluePair(1, 0, 0.5f, 0f)), intensity = 1f),
			),
		)

		IrDeformationEvaluator.open(ir).use { session ->
			for ((mv, gate) in listOf(0f to 0f, 1f to 0f, 1f to 0.5f, 1f to 1f, 0.5f to 0.75f)) {
				val params = mapOf("Move" to mv, "Gate" to gate)
				val geo = IrDeformationEvaluator.evaluate(ir, params)
				val pose = session.evaluate(params)

				val a0 = floatArrayOf(0f, 0f)
				val b0 = floatArrayOf(20f + 40f * mv, 0f)
				val c0 = floatArrayOf(40f, 20f * mv)
				val c1 = floatArrayOf(50f + 10f * mv, 0f)

				// G0: intensity = gate (must not double-multiply static 0.25)
				val a0Prev = a0.copyOf(); val b0Prev = b0.copyOf()
				for (k in 0..1) {
					a0[k] = a0Prev[k] + (b0Prev[k] - a0Prev[k]) * 0.3f * gate
					b0[k] = b0Prev[k] + (a0Prev[k] - b0Prev[k]) * 0.5f * gate
				}
				// G1: intensity = 0.8
				val b1Prev = b0.copyOf(); val c0Prev = c0.copyOf()
				for (k in 0..1) {
					b0[k] = b1Prev[k] + (c0Prev[k] - b1Prev[k]) * 0.4f * 0.8f
					c0[k] = c0Prev[k] + (b1Prev[k] - c0Prev[k]) * 0.6f * 0.8f
				}
				// G2: C.v1 follows C.v0 with weight 0.5
				for (k in 0..1) {
					c1[k] = c1[k] + (c0[k] - c1[k]) * 0.5f
				}

				// Compare session canvas Y-down positions directly
				assertEquals(a0[0], pose.positions.getValue("A")[0], 1e-4f)
				assertEquals(a0[1], pose.positions.getValue("A")[1], 1e-4f)
				assertEquals(b0[0], pose.positions.getValue("B")[0], 1e-4f)
				assertEquals(b0[1], pose.positions.getValue("B")[1], 1e-4f)
				assertEquals(c0[0], pose.positions.getValue("C")[0], 1e-4f)
				assertEquals(c0[1], pose.positions.getValue("C")[1], 1e-4f)
				assertEquals(c1[0], pose.positions.getValue("C")[2], 1e-4f)
				assertEquals(c1[1], pose.positions.getValue("C")[3], 1e-4f)

				// Compare evaluate() Y-up world positions
				assertEquals(c0[0], geo.worldPositions.getValue("C")[0], 1e-4f)
				assertEquals(-c0[1], geo.worldPositions.getValue("C")[1], 1e-4f)
			}
		}
	}

	/** Without keys of its own an influence moves the vertices from the place it has for them, or else from that of the mesh. */
	@Test
	fun influenceWithoutKeysTakesTheVerticesFromRest() {
		val rest = floatArrayOf(0.25f, 0.5f, 0.5f, 0.25f, 0.75f, 0.75f)
		val own = floatArrayOf(0.1f, 0.2f, 0.9f, 0.3f)
		val warp = Deformer.Warp(
			"W", "W", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(500f, 1200f, 3100f, 1200f, 500f, 4200f, 3100f, 4200f))),
		)
		fun check(label: String, vertices: IntArray, weights: FloatArray, places: FloatArray?, from: FloatArray) {
			val influence = DeformInfluence(
				InfluenceSource.DeformerChain("W"), Floats.of(weights), InfluenceBlendMode.WEIGHTED_SUM, Ints.of(vertices), 1f,
				sourceRestPositions = places?.let(Floats::of),
			)
			val mesh = Mesh("M", "M", null, geometry = MeshGeometry(Floats.of(rest), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)), offsets = null, influences = listOf(influence))
			val points = IrDeformationEvaluator.evaluate(RigIR(canvas = Canvas(5000f, 6000f), parameters = emptyList(), deformers = listOf(warp), meshes = listOf(mesh)), emptyMap()).worldPositions.getValue("M")
			for (k in points.indices) {
				val entry = if (vertices.isEmpty()) k / 2 else vertices.indexOf(k / 2)
				val moved = if (entry < 0) rest[k].toDouble() else {
					val at = from[entry * 2 + k % 2].toDouble()
					rest[k] + weights[entry] * ((if (k % 2 == 0) 500 + 2600 * at else 1200 + 3000 * at) - rest[k])
				}
				val want = if (k % 2 == 0) moved else -moved
				assertTrue(abs(points[k] - want) <= 0.002, "$label: coordinate $k is ${points[k]}, not $want")
			}
		}
		check("painted on the mesh", intArrayOf(), floatArrayOf(0f, 0.4f, 1f), null, rest)
		check("some vertices of the mesh", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), null, floatArrayOf(0.75f, 0.75f, 0.25f, 0.5f))
		check("vertices with places of their own", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), own, own)
		check("a place for the first one only", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), own.copyOf(2), floatArrayOf(0.1f, 0.2f, 0.25f, 0.5f))
	}
}
