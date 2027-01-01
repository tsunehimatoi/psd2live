/** Verifies capability scan loss reporting across default, runtime, Cubism, glTF, and raster profiles. */
package io.github.psd2live.format.compile

import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CapabilityScanGovernanceTest {
	private fun sampleIr(): RigIR {
		val geom = MeshGeometry(
			positions = Floats.values(0f, 0f, 10f, 0f, 10f, 10f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 1f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		val sim = SimulationIR(
			id = "SimHair",
			fps = 60f,
			substeps = 4,
			gravityX = 0f,
			gravityY = -1f,
			windX = 0f,
			windY = 0f,
			pinCompliance = 0f,
			targets = listOf(SimTarget("M_bone", 3)),
			particles = SimParticles(
				invMass = Floats.values(0f, 1f, 1f),
				damping = Floats.values(0.9f, 0.9f, 0.9f),
				windFactor = Floats.values(1f, 1f, 1f),
				pinWeight = Floats.values(1f, 0f, 0f),
				goalCompliance = Floats.values(0f, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY),
				goalOffsetX = Floats.values(0f, 0f, 0f),
				goalOffsetY = Floats.values(0f, 0f, 0f),
				anchorMesh = listOf("", "", ""),
				anchorVertex = Ints.values(0, 0, 0),
			),
			stretch = SimStretch(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			triangles = SimTriangles(Ints.Empty, Ints.Empty, Ints.Empty, Floats.Empty),
			bends = SimBends(Ints.Empty, Ints.Empty, Floats.Empty),
			welds = SimWelds(Ints.Empty, Ints.Empty, Floats.Empty, Floats.Empty, Floats.Empty),
			longRange = SimLongRange(Ints.Empty, Ints.Empty, Floats.Empty),
			parameters = emptyList(),
			physicsGroups = emptyList(),
			statics = emptyList(),
			colliders = listOf("ColHead"),
		)
		return RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("ParamA", "A", -1f, 1f, 0f)),
			bones = listOf(Bone("B0", "RootBone", restX = 50f, restY = 50f, length = 30f)),
			parts = listOf(Part("PartA", "A", emptyList()), Part("PartB", "B", emptyList())),
			meshes = listOf(
				Mesh(
					id = "M_bone",
					name = "BoneMesh",
					parent = null,
					geometry = geom,
					offsets = null,
					influences = listOf(DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_LBS)),
				),
				Mesh(
					id = "M_chain",
					name = "ChainMesh",
					parent = null,
					geometry = geom,
					offsets = null,
					influences = listOf(DeformInfluence(InfluenceSource.DeformerChain(null), Floats.values(0.5f, 0.5f, 0.5f), InfluenceBlendMode.WEIGHTED_SUM)),
				),
			),
			advanced = AdvancedIR(
				simulations = listOf(sim),
				colliders = listOf(ColliderIR("ColHead", capsule = false, radiusA = 10f)),
				meshColliders = listOf(MeshColliderIR(mesh = "M_bone")),
				wallColliders = listOf(WallColliderIR("WallDesk", points = Floats.values(0f, 0f, 20f, 0f))),
				dynamicSurfaces = listOf(DynamicSurfaceIR("SurfPhone", "M_bone")),
				touchPolicies = mapOf("M_bone" to 2),
				logicGraph = LogicGraphIR(registerCount = 1, stateSlots = 0, ops = listOf(GraphOpIR.Const(0, 1f))),
				expressions = listOf(ExpressionIR("ExprHappy", "Happy", 0.2f, 0.2f, listOf(ExpressionParameter("ParamA", ExpressionBlend.ADD, 1f)))),
				pose = PoseIR(0.5f, listOf(listOf(PoseEntry("PartA"), PoseEntry("PartB")))),
			),
		)
	}

	@Test fun defaultProfileAuditsBonesInfluencesAndAllAdvancedFeatures() {
		val losses = CapabilityScan.scan(sampleIr(), CapabilityProfile(), ExportOptions("hero"))

		assertTrue(losses.any { it.objectId == "B0" && it.feature == Feature.BONES && it.handling == Handling.BAKED }, "Expected bone loss: $losses")
		assertTrue(losses.any { it.objectId == "M_bone" && it.feature == Feature.SKINNING && it.handling == Handling.BAKED }, "Expected M_bone skinning loss: $losses")
		assertTrue(losses.any { it.objectId == "M_chain" && it.feature == Feature.SKINNING && it.handling == Handling.BAKED }, "Expected M_chain skinning loss: $losses")
		assertTrue(losses.any { it.objectId == "SimHair" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED }, "Expected simulation loss: $losses")
		assertTrue(losses.any { it.objectId == "ColHead" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED }, "Expected collider loss: $losses")
		assertTrue(losses.any { it.objectId == "M_bone" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED }, "Expected mesh collider loss: $losses")
		assertTrue(losses.any { it.objectId == "WallDesk" && it.feature == Feature.PHYSICS && it.handling == Handling.DROPPED }, "Expected wall collider loss: $losses")
		assertTrue(losses.any { it.objectId == "SurfPhone" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED }, "Expected dynamic surface loss: $losses")
		assertTrue(losses.any { it.objectId == "M_bone" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED && "Touch policy" in it.note }, "Expected touch policy loss: $losses")
		assertTrue(losses.any { it.objectId == "*" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED && "Logic graph" in it.note }, "Expected logic graph loss: $losses")
		assertTrue(losses.any { it.objectId == "ExprHappy" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED }, "Expected expression loss: $losses")
		assertTrue(losses.any { it.objectId == "*" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED && "Pose" in it.note }, "Expected pose loss: $losses")
	}

	@Test fun runtimeProfileEmitsNoFalseLossesForSupportedCapabilities() {
		val p2lrtProfile = CapabilityProfile(
			bones = true,
			skinning = true,
			warpLattice = true,
			parameterGrid = 8,
			blendShapes = true,
			timeline = true,
			physics = PhysicsSupport.PARAMETER_PENDULUM,
			blendModes = ColorBlend.entries.toSet(),
			masks = MaskSupport.TEXTURE_ALPHA,
			keyedDrawOrder = true,
			glue = false,
			hitAreas = true,
		)
		val losses = CapabilityScan.scan(sampleIr(), p2lrtProfile, ExportOptions("hero"))
		assertEquals(emptyList(), losses, "Full runtime profile should report zero losses for supported features")
	}

	@Test fun cubismAndSkinnedProfilesAuditOnlyUnsupportedCapabilities() {
		val cubismProfile = CapabilityProfile(
			warpLattice = true,
			parameterGrid = 3,
			blendShapes = true,
			timeline = true,
			physics = PhysicsSupport.PARAMETER_PENDULUM,
			blendModes = ColorBlend.entries.toSet(),
			masks = MaskSupport.TEXTURE_ALPHA,
			keyedDrawOrder = true,
			glue = true,
			hitAreas = true,
		)
		val cubismLosses = CapabilityScan.scan(sampleIr(), cubismProfile, ExportOptions("hero"))
		assertTrue(cubismLosses.any { it.objectId == "B0" && it.feature == Feature.BONES })
		assertTrue(cubismLosses.any { it.objectId == "M_bone" && it.feature == Feature.SKINNING })
		assertTrue(cubismLosses.any { it.objectId == "SimHair" && it.feature == Feature.PHYSICS })
		assertTrue(cubismLosses.any { it.objectId == "SurfPhone" && it.feature == Feature.STRUCTURE })
		assertFalse(cubismLosses.any { it.objectId == "ExprHappy" }, "Cubism sidecars support expressions; must not duplicate")
		assertFalse(cubismLosses.any { "Pose" in it.note }, "Cubism sidecars support pose; must not duplicate Cmo3 sidecarLosses")

		val gltfProfile = CapabilityProfile(bones = true, skinning = true, parameterGrid = 1, timeline = true)
		val gltfLosses = CapabilityScan.scan(sampleIr(), gltfProfile, ExportOptions("hero"))
		assertFalse(gltfLosses.any { it.feature == Feature.BONES }, "glTF supports native bones")
		assertFalse(gltfLosses.any { it.objectId == "M_bone" && it.feature == Feature.SKINNING }, "glTF supports bone skinning influences")
		assertTrue(gltfLosses.any { it.objectId == "M_chain" && it.feature == Feature.SKINNING && it.handling == Handling.BAKED }, "glTF must report DeformerChain influence baking")
		assertTrue(gltfLosses.any { it.objectId == "ExprHappy" && it.feature == Feature.STRUCTURE && it.handling == Handling.DROPPED })
		assertTrue(gltfLosses.any { "Pose" in it.note && it.handling == Handling.DROPPED })
	}

	@Test fun rasterProfileReportsSimulationPhysicsWhenPhysicsGroupsEmpty() {
		val losses = CapabilityScan.scan(sampleIr(), CapabilityProfile(structure = false), ExportOptions("hero"))
		assertTrue(losses.any { it.feature == Feature.STRUCTURE && it.handling == Handling.BAKED })
		assertTrue(losses.any { it.feature == Feature.PHYSICS && it.handling == Handling.BAKED })
	}
}
