package io.github.psd2live.targets.runtime

import io.github.psd2live.format.eval.IrDeformationEvaluator
import io.github.psd2live.format.eval.P2lRuntime
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cross-evaluator parity matrix locking the shared Kotlin `:format-eval` math kernel against
 * the native Rust runtime (`p2l_runtime`) across edge-case deformation primitives.
 */
class EvaluatorParityMatrixTest {

	private fun assertKotlinMatchesRust(
		ir: RigIR,
		poses: List<Map<String, Float>>,
		vertexEps: Float = 1e-3f,
		scalarEps: Float = 1e-4f,
	) {
		val runtime = P2lRuntime.load(nativeRuntimeLibrary()) ?: error("Failed to load native runtime")
		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))
		runtime.load(bytes).use { rig ->
			val rustIndexById = rig.meshIds.withIndex().associate { it.value to it.index }
			for ((poseIdx, pose) in poses.withIndex()) {
				rig.set(pose)
				rig.evaluate()
				val kotlinPose = IrDeformationEvaluator.evaluate(ir, pose)
				for ((meshId, rustIdx) in rustIndexById) {
					val rustOp = rig.opacity(rustIdx)
					val kotlinOp = kotlinPose.opacity[meshId] ?: 0f
					assertTrue(
						abs(rustOp - kotlinOp) <= scalarEps,
						"pose#$poseIdx $pose mesh=$meshId opacity mismatch: rust=$rustOp kotlin=$kotlinOp",
					)
					val kotlinVerts = kotlinPose.worldPositions[meshId] ?: continue
					val rustVerts = rig.vertices(rustIdx)
					assertTrue(
						rustVerts.size == kotlinVerts.size,
						"pose#$poseIdx $pose mesh=$meshId vertex count mismatch: rust=${rustVerts.size} kotlin=${kotlinVerts.size}",
					)
					for (v in 0 until kotlinVerts.size / 2) {
						val kx = kotlinVerts[v * 2]
						val ky = -kotlinVerts[v * 2 + 1]
						val rx = rustVerts[v * 2]
						val ry = rustVerts[v * 2 + 1]
						assertTrue(
							abs(rx - kx) <= vertexEps && abs(ry - ky) <= vertexEps,
							"pose#$poseIdx $pose mesh=$meshId v=$v mismatch: rust=($rx,$ry) kotlin=($kx,$ky)",
						)
					}
				}
			}
		}
	}

	@Test
	fun skinDqsOverweightAndLbsParity() {
		val pPose = Parameter("Pose", "Pose", 0f, 2f, 0f)
		fun bone(id: String) = Bone(
			id = id,
			name = id,
			restX = 50f,
			restY = 0f,
			restAngle = 0f,
			length = 40f,
			pivot = KeyGrid(
				listOf(KeyAxis("Pose", Floats.values(0f, 1f, 2f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(50f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(55f, 10f, 60f, 1.4f)),
					KeyCell(Ints.values(2), Pivot(40f, -15f, -45f, 0.8f)),
				),
			),
		)
		val geo = MeshGeometry(
			positions = Floats.values(50f, -10f, 90f, 0f, 70f, 20f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		val dqsMesh = Mesh(
			id = "M_DQS",
			name = "M_DQS",
			parent = null,
			geometry = geo,
			offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.9f, 0.5f, 0.2f), InfluenceBlendMode.SKIN_DQS),
				DeformInfluence(InfluenceSource.Bone("B1"), Floats.values(0.7f, 0.5f, 0.1f), InfluenceBlendMode.SKIN_DQS),
			),
		)
		val lbsMesh = Mesh(
			id = "M_LBS",
			name = "M_LBS",
			parent = null,
			geometry = geo,
			offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(0.6f, 0.4f, 0.0f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("B1"), Floats.values(0.4f, 0.2f, 0.5f), InfluenceBlendMode.SKIN_LBS),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pPose),
			bones = listOf(bone("B0"), bone("B1")),
			meshes = listOf(dqsMesh, lbsMesh),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(
			ir,
			listOf(
				mapOf("Pose" to 0f),
				mapOf("Pose" to 0.35f),
				mapOf("Pose" to 1f),
				mapOf("Pose" to 1.6f),
				mapOf("Pose" to 2f),
			),
		)
	}

	@Test
	fun intensityModulatorOutOfRangeFallbackAndClampingParity() {
		val pTrack = Parameter("Track", "Track", -1f, 2f, 0f)
		val pBoost = Parameter("Boost", "Boost", -1f, 1f, 0f, blend = true)
		val rot = Deformer.Rotation(
			id = "R0",
			name = "R0",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Track", Floats.values(-1f, 2f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(100f, 20f, 0f, 1f)),
				),
			),
		)
		val mod = IntensityModulator(
			base = 0.25f,
			track = KeyGrid(
				listOf(KeyAxis("Track", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), ChannelValue.Scalar(0.5f)),
					KeyCell(Ints.values(1), ChannelValue.Scalar(0.8f)),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "Boost",
					keys = Floats.values(-1f, 0f, 1f),
					neutralIndex = 1,
					shapes = listOf(-0.5f, null, 1.5f),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "M0",
			parent = null,
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("R0"),
					weights = Floats.values(1f, 0.5f, 0f),
					blendMode = InfluenceBlendMode.WEIGHTED_SUM,
					intensity = 1f,
					intensityModulators = listOf(mod),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pTrack, pBoost),
			deformers = listOf(rot),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(
			ir,
			listOf(
				mapOf("Track" to -0.5f, "Boost" to 0f),
				mapOf("Track" to 0.5f, "Boost" to 0f),
				mapOf("Track" to 0.5f, "Boost" to -1f),
				mapOf("Track" to 0.5f, "Boost" to 1f),
				mapOf("Track" to 1.5f, "Boost" to 0.5f),
			),
		)
	}

	@Test
	fun repeatWrappingUnclampedOpacityAndPartGatingParity() {
		val pRepeat = Parameter("Rep", "Rep", 0f, 10f, 0f, repeat = true)
		val pPartGate = Parameter("Gate", "Gate", 0f, 2f, 0f)
		val rot = Deformer.Rotation(
			id = "R0",
			name = "R0",
			parent = null,
			part = "P_Sub",
			baseAngle = 0f,
			opacity = 0.5f,
			pivot = KeyGrid(
				listOf(KeyAxis("Rep", Floats.values(0f, 10f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(50f, 0f, 0f, 1f)),
				),
			),
		)
		val bone = Bone(
			id = "B0",
			name = "B0",
			part = "P_Sub",
			restX = 0f,
			restY = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Rep", Floats.values(0f, 10f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(0f, 0f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(20f, 0f, 0f, 1f)),
				),
			),
		)
		val partGateGrid = KeyGrid<ChannelValue>(
			listOf(KeyAxis("Gate", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(500f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(500f)),
			),
		)
		val pRoot = Part("P_Root", "Root", listOf(ChildRef.PartRef("P_Sub")), channels = mapOf(Channel.DRAW_ORDER to partGateGrid))
		val pSub = Part("P_Sub", "Sub", listOf(ChildRef.MeshRef("M_Child")))
		val pOther = Part("P_Other", "Other", listOf(ChildRef.MeshRef("M_Cross")))
		val geo = MeshGeometry(
			positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		// Mesh opacity 2.0 * parent deformer opacity 0.5 -> must equal 1.0 (not 0.5) when active, 0.0 when gated.
		val mChild = Mesh("M_Child", "Child", parent = "R0", geometry = geo, offsets = null, opacity = 2.0f)
		// Mesh in active part P_Other, skinned by Bone B0 whose owning part P_Sub gets gated when Gate=1.5.
		val mCross = Mesh(
			id = "M_Cross",
			name = "Cross",
			parent = null,
			geometry = geo,
			offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("B0"), Floats.values(1f, 1f, 1f), InfluenceBlendMode.SKIN_DQS),
			),
		)
		val slice = SurfaceSlice("S0", "Slice", meshId = "M_Child", indices = Ints.values(0, 1, 2), opacity = 1.6f)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pRepeat, pPartGate),
			parts = listOf(pRoot, pSub, pOther),
			rootChildren = listOf(ChildRef.PartRef("P_Root"), ChildRef.PartRef("P_Other")),
			deformers = listOf(rot),
			bones = listOf(bone),
			meshes = listOf(mChild, mCross),
			surfaceSlices = listOf(slice),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(
			ir,
			listOf(
				mapOf("Rep" to 0f, "Gate" to 0.5f),
				mapOf("Rep" to 5f, "Gate" to 0.5f),
				mapOf("Rep" to 10f, "Gate" to 0.5f),
				mapOf("Rep" to 12.5f, "Gate" to 0.5f),
				mapOf("Rep" to -2.5f, "Gate" to 0.5f),
				mapOf("Rep" to Float.NaN, "Gate" to 0.5f),
				mapOf("Rep" to 5f, "Gate" to 1.5f),
			),
		)
	}

	@Test
	fun collapsedWarpInheritedRotationAndDuplicateLimitKnotsParity() {
		val pCollapse = Parameter("Collapse", "Collapse", 0f, 1f, 0f)
		val pBlend = Parameter("Blend", "Blend", 0f, 1f, 0f, blend = true)
		val pLimit = Parameter("Lim", "Lim", 0f, 1f, 0.5f)
		val warp = Deformer.Warp(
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
		)
		val childRot = Deformer.Rotation(
			id = "R1",
			name = "R1",
			parent = "W0",
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("Collapse", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(0.5f, 0.5f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(0.5f, 0.5f, 0f, 1f)),
				),
			),
		)
		val mesh = Mesh(
			id = "M0",
			name = "M0",
			parent = "R1",
			geometry = MeshGeometry(
				positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				indices = Ints.values(0, 1, 2),
			),
			offsets = null,
			shapes = listOf(
				BlendBinding(
					parameter = "Blend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(
						null,
						MeshShape(Floats.values(0f, 0f, 20f, 0f, 0f, 20f), 500f, 1f, Rgb.White, Rgb.Black),
					),
					limits = listOf(
						BlendLimit(
							parameter = "Lim",
							points = listOf(
								BlendLimitPoint(0f, 0f),
								BlendLimitPoint(0.5f, 0.25f),
								BlendLimitPoint(0.5f, 0.75f),
								BlendLimitPoint(1f, 1f),
							),
						),
					),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pCollapse, pBlend, pLimit),
			deformers = listOf(warp, childRot),
			meshes = listOf(mesh),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(
			ir,
			listOf(
				mapOf("Collapse" to 0f, "Blend" to 1f, "Lim" to 0.25f),
				mapOf("Collapse" to 0f, "Blend" to 1f, "Lim" to 0.5f),
				mapOf("Collapse" to 0f, "Blend" to 1f, "Lim" to 0.75f),
				mapOf("Collapse" to 1f, "Blend" to 0.5f, "Lim" to 0.5f),
			),
		)
	}

	@Test
	fun blendShapeOpacityClampsToUnitBeforeParentMultiplyWhileKeyformOpacityDoesNot() {
		val pBlend = Parameter("B", "B", 0f, 1f, 0f, blend = true)
		val parent = Deformer.Rotation(
			id = "R0",
			name = "R0",
			parent = null,
			part = null,
			baseAngle = 0f,
			opacity = 0.5f,
			pivot = KeyGrid(emptyList(), listOf(KeyCell(Ints.values(), Pivot(0f, 0f, 0f, 1f)))),
		)
		val geo = MeshGeometry(
			positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		// Mesh with BlendShape pushing local opacity to 1.6 must clamp to 1.0 BEFORE multiplying 0.5 -> 0.5.
		val mBlend = Mesh(
			id = "M_Blend",
			name = "M_Blend",
			parent = "R0",
			geometry = geo,
			offsets = null,
			opacity = 0.6f,
			shapes = listOf(
				BlendBinding(
					parameter = "B",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, MeshShape(Floats.values(0f, 0f, 0f, 0f, 0f, 0f), 500f, 1.6f, Rgb.White, Rgb.Black)),
				),
			),
		)
		// Mesh WITHOUT BlendShape at local opacity 1.6 multiplies 0.5 before final clamp -> 0.8.
		val mPlain = Mesh(
			id = "M_Plain",
			name = "M_Plain",
			parent = "R0",
			geometry = geo,
			offsets = null,
			opacity = 1.6f,
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(pBlend),
			deformers = listOf(parent),
			meshes = listOf(mBlend, mPlain),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(ir, listOf(mapOf("B" to 0f), mapOf("B" to 1f)))
		val pose1 = IrDeformationEvaluator.evaluate(ir, mapOf("B" to 1f))
		assertTrue(abs(pose1.opacity.getValue("M_Blend") - 0.5f) < 1e-4f, "Expected 0.5, got ${pose1.opacity["M_Blend"]}")
		assertTrue(abs(pose1.opacity.getValue("M_Plain") - 0.8f) < 1e-4f, "Expected 0.8, got ${pose1.opacity["M_Plain"]}")
	}

	@Test
	fun deformerOpacityChainOverOneAndZeroOpacityIsolatedGroupCullMatchAcrossEvaluators() {
		val p = Parameter("P", "P", 0f, 1f, 0f)
		// Parent deformer with opacity 1.6 > 1.0, child deformer with opacity 0.5 -> product 0.8 (not 0.5).
		val parent = Deformer.Rotation(
			id = "R_Parent",
			name = "R_Parent",
			parent = null,
			part = null,
			baseAngle = 0f,
			opacity = 1.6f,
			pivot = KeyGrid(emptyList(), listOf(KeyCell(Ints.values(), Pivot(0f, 0f, 0f, 1f)))),
		)
		val child = Deformer.Rotation(
			id = "R_Child",
			name = "R_Child",
			parent = "R_Parent",
			part = null,
			baseAngle = 0f,
			opacity = 0.5f,
			pivot = KeyGrid(emptyList(), listOf(KeyCell(Ints.values(), Pivot(0f, 0f, 0f, 1f)))),
		)
		val geo = MeshGeometry(
			positions = Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
			uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
			indices = Ints.values(0, 1, 2),
		)
		val mChain = Mesh(id = "M_Chain", name = "M_Chain", parent = "R_Child", geometry = geo, offsets = null, opacity = 1f)
		val mIso = Mesh(id = "M_Iso", name = "M_Iso", parent = null, geometry = geo, offsets = null, opacity = 1f)
		val opTrack = KeyGrid<ChannelValue>(
			listOf(KeyAxis("P", Floats.values(0f, 1f))),
			listOf(
				KeyCell(Ints.values(0), ChannelValue.Scalar(0f)),
				KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(p),
			parts = listOf(
				Part(id = "PartMain", name = "PartMain", children = listOf(ChildRef.MeshRef("M_Chain"))),
				Part(
					id = "PartIso",
					name = "PartIso",
					children = listOf(ChildRef.MeshRef("M_Iso")),
					groupMode = GroupMode.ISOLATED,
					channels = mapOf(Channel.OPACITY to opTrack),
					composite = Composite(opacity = 1f),
				),
			),
			rootChildren = listOf(ChildRef.PartRef("PartMain"), ChildRef.PartRef("PartIso")),
			deformers = listOf(parent, child),
			meshes = listOf(mChain, mIso),
		).withDerivedRenderRoot()

		assertKotlinMatchesRust(ir, listOf(mapOf("P" to 0f), mapOf("P" to 1f)))
		val pose0 = IrDeformationEvaluator.evaluate(ir, mapOf("P" to 0f))
		assertTrue(abs(pose0.opacity.getValue("M_Chain") - 0.8f) < 1e-4f, "Expected 0.8, got ${pose0.opacity["M_Chain"]}")

		val rt = P2lRuntime.load(nativeRuntimeLibrary()) ?: error("Failed to load native runtime")
		val bytes = P2lrt.write(ir, P2lrt.Options(version = 2, advanced = false))
		rt.load(bytes).use { rig ->
			rig.set(mapOf("P" to 0f))
			rig.evaluate()
			assertEquals(listOf("M_Chain"), rig.renderOrder().map { rig.meshIds[it] }, "Zero-opacity isolated group must be culled from renderOrder")
			rig.set(mapOf("P" to 1f))
			rig.evaluate()
			assertEquals(setOf("M_Chain", "M_Iso"), rig.renderOrder().map { rig.meshIds[it] }.toSet())
		}
	}
}
