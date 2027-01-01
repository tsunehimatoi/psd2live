/** Verifies binary and split-object round-tripping for bones, influences, surface slices, modulators, and advanced IR fields. */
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

	@Test
	fun roundTripsIntensityModulatorsInV9AndObjects() {
		val pBase = Parameter("P_Base", "Base", 0f, 1f, 0f)
		val pMorph = Parameter("P_Morph", "Morph", 0f, 1f, 0f, blend = true)
		val pGate = Parameter("P_Gate", "Gate", 0f, 1f, 1f)
		val mod = IntensityModulator(
			base = 0.75f,
			track = KeyGrid(
				listOf(KeyAxis("P_Base", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.of(intArrayOf(0)), ChannelValue.Scalar(1f)),
					KeyCell(Ints.of(intArrayOf(1)), ChannelValue.Scalar(0.5f)),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "P_Morph",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, 0f),
					limits = listOf(BlendLimit("P_Gate", listOf(BlendLimitPoint(0f, 0f), BlendLimitPoint(1f, 1f)))),
				),
			),
		)
		val inf = DeformInfluence(
			source = InfluenceSource.DeformerChain(null),
			weights = Floats.values(0.5f),
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			vertexIndices = Ints.of(intArrayOf(0)),
			intensity = 1f,
			intensityModulators = listOf(mod),
			sourceRestPositions = Floats.values(20f, 30f),
			id = "inf_mod",
		)
		val mesh = Mesh(
			id = "Mesh_Mod",
			name = "Mod",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.of(intArrayOf(0, 1, 2)),
			),
			offsets = null,
			influences = listOf(inf),
		)
		val ir = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = listOf(pBase, pMorph, pGate),
			parts = listOf(Part("Part_0", "P0", listOf(ChildRef.MeshRef("Mesh_Mod")))),
			rootChildren = listOf(ChildRef.PartRef("Part_0")),
			meshes = listOf(mesh),
		)

		val encoded = RigIrBinary.encode(ir)
		assertEquals(ir, RigIrBinary.decode(encoded))
		assertEquals(ir, RigIrObjects.join(RigIrObjects.split(ir)))

		// FRAME object omits meshes so legacy v4 workers do not see a v8/v9 frame version bump.
		val split = RigIrObjects.split(ir)
		val frameStream = java.io.DataInputStream(split.frame.inputStream())
		assertEquals(0x5052494F, frameStream.readInt())
		assertEquals(6, frameStream.readInt())
	}

	@Test
	fun roundTripsExtendedAdvancedIrV10FieldsAndObjects() {
		val ir = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = listOf(Parameter("P1", "P1", -1f, 1f, 0f)),
			meshes = listOf(
				Mesh(
					id = "m1",
					name = "m1",
					parent = null,
					geometry = MeshGeometry(Floats.values(0f, 0f, 10f, 0f, 0f, 10f), Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Ints.values(0, 1, 2)),
					offsets = null,
				),
			),
			advanced = AdvancedIR(
				simulations = listOf(
					SimulationIR(
						id = "sim1", fps = 60f, substeps = 4, gravityX = 0f, gravityY = -9.8f, windX = 0f, windY = 0f, pinCompliance = 0f,
						targets = listOf(SimTarget("m1", 3)),
						particles = SimParticles(
							invMass = Floats.values(0f, 1f, 1f),
							damping = Floats.values(0.9f, 0.9f, 0.9f),
							windFactor = Floats.values(0f, 1f, 1f),
							pinWeight = Floats.values(1f, 0f, 0f),
							goalCompliance = Floats.values(0f, 1f, 1f),
							goalOffsetX = Floats.values(0f, 0f, 0f),
							goalOffsetY = Floats.values(0f, 0f, 0f),
							anchorMesh = listOf("", "", ""),
							anchorVertex = Ints.values(0, 1, 2),
							collKind = Ints.values(0, 2, 3),
							collWeight = Floats.values(0f, 1f, 0.5f),
							collDirX = Floats.values(0f, 1f, 0f),
							collDirY = Floats.values(0f, 0f, 1f),
						),
						stretch = SimStretch(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
						triangles = SimTriangles(Ints.Empty, Ints.Empty, Ints.Empty, Floats.Empty),
						bends = SimBends(Ints.Empty, Ints.Empty, Floats.Empty),
						welds = SimWelds(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
						longRange = SimLongRange(Ints.Empty, Ints.Empty, Floats.Empty),
						parameters = emptyList(),
						physicsGroups = emptyList(),
						statics = emptyList(),
						colliders = listOf("col1"),
					),
				),
				colliders = listOf(
					ColliderIR(
						id = "col1", capsule = false, radiusA = 12f,
						mode = 2, stiffness = 0.7f, restitution = 0.3f, normalAngle = 45f,
						openArcStart = 10f, openArcSweep = 90f, inside = true,
					),
				),
				touchPolicies = mapOf("m1" to 2),
				logicGraph = LogicGraphIR(
					registerCount = 4,
					stateSlots = 1,
					inputs = listOf(GraphInputIR("in0", 0.5f)),
					ops = listOf(
						GraphOpIR.ReadInput(0, 0),
						GraphOpIR.Const(1, 0.25f),
						GraphOpIR.Add(0, 1, 2),
						GraphOpIR.WriteParam("P1", 2, 1, GraphWriteMode.ADD),
					),
					machines = listOf(
						StateMachineIR(
							id = "sm1",
							initialState = "idle",
							states = listOf(SmStateIR("idle", clip = "c1", layer = 0, fadeIn = 0.2f)),
							transitions = listOf(SmTransitionIR(from = null, to = "idle", condReg = 2, priority = 1, fadeTime = 0.1f)),
						),
					),
				),
				meshColliders = listOf(
					MeshColliderIR(
						mesh = "m1", friction = 0.4f, margin = 2f, mode = 1,
						extendTop = 1f, extendBottom = 2f, extendLeft = 3f, extendRight = 4f,
						stiffness = 0.8f, restitution = 0.1f, normalAngle = 60f, simMask = 3L,
						openEdges = listOf(0, 2), inside = true,
					),
				),
				dynamicSurfaces = listOf(DynamicSurfaceIR("surf1", "m1", 0.1f, 0.2f, 0.9f, 0.2f, 0.9f, 0.8f, 0.1f, 0.8f)),
				wallColliders = listOf(
					WallColliderIR(
						id = "wall1", mesh = "m1", vertex = 1,
						points = Floats.values(0f, 0f, 20f, 10f),
						openSegments = listOf(0), twoSided = true, flipNormal = true,
						friction = 0.3f, stiffness = 0.9f, restitution = 0.2f, simMask = 5,
					),
				),
			),
		)

		val encoded = RigIrBinary.encode(ir)
		assertEquals(ir, RigIrBinary.decode(encoded))
		assertEquals(ir, RigIrObjects.join(RigIrObjects.split(ir)))
	}

	@Test
	fun wide64BitSimMaskAndSimIdsRoundTripAndPreserveLegacyEncodingVersion() {
		val highMask = (1L shl 0) or (1L shl 31) or (1L shl 35) or (1L shl 63)
		val wideCollider = MeshColliderIR(
			mesh = "m1",
			simMask = highMask,
			simIds = listOf("sim_0", "sim_31", "sim_35", "sim_63", "sim_70"),
		)
		val irWide = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = emptyList(),
			advanced = AdvancedIR(meshColliders = listOf(wideCollider)),
		)
		assertEquals(RigIrBinary.WIDE_SIM_MASK, RigIrBinary.encodingVersion(irWide))
		val encodedWide = RigIrBinary.encode(irWide)
		assertEquals(irWide, RigIrBinary.decode(encodedWide))
		assertEquals(irWide, RigIrObjects.join(RigIrObjects.split(irWide)))

		// 0xFFFFFFFFL (bits 0..31 only, distinct from -1L all-sims) MUST encode as WIDE_SIM_MASK so it does not collide with -1L.
		val irLow32Full = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = emptyList(),
			advanced = AdvancedIR(meshColliders = listOf(MeshColliderIR(mesh = "m1", simMask = 0xFFFFFFFFL))),
		)
		assertEquals(RigIrBinary.WIDE_SIM_MASK, RigIrBinary.encodingVersion(irLow32Full))
		assertEquals(irLow32Full, RigIrBinary.decode(RigIrBinary.encode(irLow32Full)))
		assertEquals(irLow32Full, RigIrObjects.join(RigIrObjects.split(irLow32Full)))

		// A collider using only <=32-bit mask (not colliding with -1) with empty simIds keeps ADVANCED_V2 encoding version.
		val irNarrow = RigIR(
			canvas = Canvas(128f, 128f),
			parameters = emptyList(),
			advanced = AdvancedIR(meshColliders = listOf(MeshColliderIR(mesh = "m1", simMask = 1L shl 31))),
		)
		assertEquals(RigIrBinary.ADVANCED_V2, RigIrBinary.encodingVersion(irNarrow))
		assertEquals(irNarrow, RigIrBinary.decode(RigIrBinary.encode(irNarrow)))
	}
}
