/** Verifies IR rig editing operations including delta remapping, parameter lifecycle, deformer unwrapping, and runtime capabilities. */
package io.github.psd2live.format.eval

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Bone
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.format.model.TilePlacement
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IrRigEditsTest {
	@Test
	fun remapMeshDeltasSupportsAllVertexSources() {
		val deltas = Floats.values(2f, 4f, 6f, 8f, 10f, 12f)
		val remapped = remapMeshDeltas(
			deltas,
			listOf(
				VertexSource.FromOld(1),
				VertexSource.AverageOf(listOf(0, 1)),
				VertexSource.LerpOf(0, 2, 0.25f),
				VertexSource.BarycentricOf(0, 1, 2, 0.5f, 0.25f, 0.25f),
				VertexSource.WeightedOf(intArrayOf(0, 2), floatArrayOf(0.4f, 0.6f)),
			),
			oldVertexCount = 3,
		)
		val expected = floatArrayOf(
			6f, 8f,
			4f, 6f,
			4f, 6f,
			5f, 7f,
			6.8f, 8.8f,
		)
		assertEquals(expected.size, remapped.size)
		for (i in expected.indices) assertEquals(expected[i], remapped[i], 1e-5f)
	}

	@Test
	fun parameterLifecycleAndRenderRootAndVisibilityWork() {
		val m1 = Mesh("m1", "m1", null, geometry = MeshGeometry(Floats.values(0f, 0f), Floats.values(0f, 0f), Ints.Empty), offsets = null)
		val m2 = Mesh("m2", "m2", null, geometry = MeshGeometry(Floats.values(1f, 1f), Floats.values(0f, 0f), Ints.Empty), offsets = null, visible = true)
		val pHidden = Part("pH", "pH", listOf(ChildRef.MeshRef("m2")), visible = false, groupMode = GroupMode.ISOLATED,
			composite = Composite(maskedByParts = listOf("pV")))
		val pVis = Part("pV", "pV", listOf(ChildRef.MeshRef("m1")), visible = true, groupMode = GroupMode.PASS_THROUGH)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("A", "A", -1f, 1f, 0f)),
			parts = listOf(pVis, pHidden),
			rootChildren = listOf(ChildRef.PartRef("pV"), ChildRef.PartRef("pH")),
			meshes = listOf(m1, m2),
		).withDerivedRenderRoot()

		assertEquals(setOf("m1"), ir.visibleMeshIds())
		// Panel order [pV, pH] reverses to [pH, pV]; pV is pass-through so m1 hoists; pH's maskedByParts expands to m1
		assertEquals(2, ir.renderRoot.children.size)
		val pHNode = ir.renderRoot.children[0] as RenderGroup
		assertEquals(listOf("m1"), pHNode.composite?.maskedBy)
		assertEquals(emptyList(), pHNode.composite?.maskedByParts)
		assertEquals(RenderMesh("m1"), ir.renderRoot.children[1])

		// Move m2 to root before pV
		val moved = ir.withOrgChildMoved(ChildRef.MeshRef("m2"), null, ChildRef.PartRef("pV"))
		assertEquals(setOf("m1", "m2"), moved.visibleMeshIds())
		// Cycle rejection returns same instance
		assertSame(moved, moved.withOrgChildMoved(ChildRef.PartRef("pV"), "pV", null))

		// Parameter create, range, keys, sync, delete
		val created = moved.withParameterCreated("B", "B", blend = true)
			.withParameterRange("A", -2f, 0.5f, 2f)
			.withParameterKeys("A", listOf(2f, -2f, 0f))
		assertEquals(listOf("B", "A"), created.parameterTree.map { (it as ParameterNode.Param).id })
		val synced = created.withParametersSyncedFromTree()
		assertEquals(listOf("B", "A"), synced.parameters.map { it.id })
		assertFailsWith<IllegalArgumentException> { synced.withParameterKeys("A", listOf(0f, 0.0005f)) }

		// Parameter delete collapses fractional part drawOrder into constant track
		val withPartTrack = synced.copy(
			parts = synced.parts.map {
				if (it.id == "pH") it.copy(
					channels = mapOf(
						Channel.DRAW_ORDER to KeyGrid(
							listOf(KeyAxis("B", Floats.values(0f, 1f))),
							listOf(
								KeyCell(Ints.values(0), ChannelValue.Scalar(500.5f)),
								KeyCell(Ints.values(1), ChannelValue.Scalar(600f)),
							),
						),
					),
				) else it
			},
		)
		val afterDelete = withPartTrack.withParametersDeleted(listOf("B"))
		assertFalse(afterDelete.parameters.any { it.id == "B" })
		val keptTrack = afterDelete.parts.first { it.id == "pH" }.channels[Channel.DRAW_ORDER]
		assertNotNull(keptTrack)
		assertTrue(keptTrack.axes.isEmpty())
		assertEquals(ChannelValue.Scalar(500.5f), keptTrack.cells.single().form)
	}

	@Test
	fun deformerDeletionUnwrapsGeometryAndRotation() {
		val rot = Deformer.Rotation(
			id = "rParent",
			name = "rParent",
			parent = null,
			part = null,
			baseAngle = 90f,
			pivot = KeyGrid.single(Pivot(10f, 20f, 0f, 2f)),
		)
		val childMesh = Mesh(
			id = "m",
			name = "m",
			parent = "rParent",
			geometry = MeshGeometry(Floats.values(1f, 0f), Floats.values(0f, 0f), Ints.Empty),
			offsets = null,
		)
		val childRot = Deformer.Rotation(
			id = "rChild",
			name = "rChild",
			parent = "rParent",
			part = null,
			baseAngle = 15f,
			pivot = KeyGrid.single(Pivot(1f, 0f, 0f, 1.5f)),
		)
		val ir = RigIR(Canvas(100f, 100f), emptyList(), deformers = listOf(rot, childRot), meshes = listOf(childMesh))
		val unwrapped = ir.withDeformerDeleted("rParent")
		assertEquals(listOf("rChild"), unwrapped.deformers.map { it.id })
		val m = unwrapped.meshes.single()
		assertNull(m.parent)
		// (1, 0) rotated 90 deg scale 2 around (10, 20) -> (10, 22)
		assertEquals(10f, m.geometry!!.positions[0], 1e-4f)
		assertEquals(22f, m.geometry!!.positions[1], 1e-4f)
		val rc = unwrapped.deformers.single() as Deformer.Rotation
		assertEquals(105f, rc.baseAngle, 1e-4f)
		assertEquals(3f, rc.pivot!!.cells.single().form.scale, 1e-4f)
	}

	@Test
	fun deformerDeletionTransformsInfluenceLocalOffsetsLocalShapesAndBoneShapes() {
		val pMove = Parameter("Move", "Move", 0f, 1f, 0f)
		val pBlend = Parameter("Blend", "Blend", 0f, 1f, 0f, blend = true)
		val rot = Deformer.Rotation(
			id = "rParent",
			name = "rParent",
			parent = null,
			part = null,
			baseAngle = 90f,
			pivot = KeyGrid.single(Pivot(10f, 20f, 0f, 2f)),
		)
		val infWithRest = DeformInfluence(
			source = InfluenceSource.DeformerChain("rParent"),
			weights = Floats.values(1f),
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			vertexIndices = Ints.values(0),
			sourceRestPositions = Floats.values(3f, 1f),
			localOffsets = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(4f, -2f))),
				),
			),
			localShapes = listOf(
				BlendBinding(
					parameter = "Blend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, MeshShape(Floats.values(1f, 5f), 500f, 1f, Rgb.White, Rgb.Black)),
				),
			),
		)
		val infNoRest = DeformInfluence(
			source = InfluenceSource.DeformerChain("rParent"),
			weights = Floats.values(0.5f),
			blendMode = InfluenceBlendMode.WEIGHTED_SUM,
			vertexIndices = Ints.values(1),
			sourceRestPositions = null,
			localOffsets = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(2f, 3f))),
				),
			),
		)
		val meshInf = Mesh(
			id = "mInf",
			name = "mInf",
			parent = null,
			geometry = MeshGeometry(
				Floats.values(0f, 0f, 5f, 2f, 10f, 0f),
				Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				Ints.values(0, 1, 2),
			),
			offsets = null,
			influences = listOf(infWithRest, infNoRest),
		)
		val boneWithPivot = Bone(
			id = "bPivot",
			name = "bPivot",
			parent = "rParent",
			restX = 2f,
			restY = 1f,
			restAngle = 15f,
			length = 10f,
			pivot = KeyGrid(
				listOf(KeyAxis("Move", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(2f, 1f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(5f, 1f, 20f, 1.5f)),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "Blend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(
						null,
						PivotShape(4f, 3f, 30f, 1.25f, flipX = false, flipY = false, opacity = 1f, multiply = Rgb.White, screen = Rgb.Black),
					),
				),
			),
		)
		val boneNoPivot = Bone(
			id = "bNoPivot",
			name = "bNoPivot",
			parent = "rParent",
			restX = 3f,
			restY = -1f,
			restAngle = 10f,
			length = 8f,
			pivot = null,
			shapes = listOf(
				BlendBinding(
					parameter = "Blend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(
						null,
						PivotShape(6f, 2f, 25f, 1.5f, flipX = false, flipY = false, opacity = 1f, multiply = Rgb.White, screen = Rgb.Black),
					),
				),
			),
		)
		val skinnedMesh = Mesh(
			id = "mSkin",
			name = "mSkin",
			parent = null,
			geometry = MeshGeometry(
				Floats.values(10f, 24f, 20f, 24f, 10f, 34f),
				Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				Ints.values(0, 1, 2),
			),
			offsets = null,
			influences = listOf(
				DeformInfluence(InfluenceSource.Bone("bPivot"), Floats.values(1f, 0.5f, 0f), InfluenceBlendMode.SKIN_LBS),
				DeformInfluence(InfluenceSource.Bone("bNoPivot"), Floats.values(0f, 0.5f, 1f), InfluenceBlendMode.SKIN_LBS),
			),
		)
		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(pMove, pBlend),
			deformers = listOf(rot),
			meshes = listOf(meshInf, skinnedMesh),
			bones = listOf(boneWithPivot, boneNoPivot),
		)
		val unwrapped = ir.withDeformerDeleted("rParent")
		assertTrue(unwrapped.deformers.isEmpty())

		// Check transformed bone shapes directly: (4, 3) rotated 90 deg scale 2 around (10, 20) -> (4, 28), scale 1.25 * 2 = 2.5
		val ubPivot = unwrapped.bones.first { it.id == "bPivot" }
		val ubShape = assertNotNull(ubPivot.shapes.single().shapes[1])
		assertEquals(4f, ubShape.x, 1e-4f)
		assertEquals(28f, ubShape.y, 1e-4f)
		assertEquals(30f, ubShape.angle, 1e-4f)
		assertEquals(2.5f, ubShape.scale, 1e-4f)

		// Verify exact evaluation parity across rest, keyed, blended, and combined poses.
		val poses = listOf(
			mapOf("Move" to 0f, "Blend" to 0f),
			mapOf("Move" to 1f, "Blend" to 0f),
			mapOf("Move" to 0f, "Blend" to 1f),
			mapOf("Move" to 0.6f, "Blend" to 0.75f),
		)
		for (pose in poses) {
			val before = IrDeformationEvaluator.evaluate(ir, pose)
			val after = IrDeformationEvaluator.evaluate(unwrapped, pose)
			for (meshId in listOf("mInf", "mSkin")) {
				val exp = before.worldPositions.getValue(meshId)
				val act = after.worldPositions.getValue(meshId)
				assertEquals(exp.size, act.size)
				for (i in exp.indices) {
					assertEquals(exp[i], act[i], 1e-3f, "$meshId[$i] at $pose")
				}
			}
			val beforeWorlds = buildDeformerWorlds(ir, pose)
			val afterWorlds = buildDeformerWorlds(unwrapped, pose)
			for (boneId in listOf("bPivot", "bNoPivot")) {
				val bw = (beforeWorlds.getValue(boneId) as IrRotationWorld).xform
				val aw = (afterWorlds.getValue(boneId) as IrRotationWorld).xform
				assertEquals(bw.ox, aw.ox, 1e-3f, "$boneId.ox at $pose")
				assertEquals(bw.oy, aw.oy, 1e-3f, "$boneId.oy at $pose")
				assertEquals(bw.c12, aw.c12, 1e-3f, "$boneId.c12 at $pose")
				assertEquals(bw.c13, aw.c13, 1e-3f, "$boneId.c13 at $pose")
				assertEquals(bw.c14, aw.c14, 1e-3f, "$boneId.c14 at $pose")
				assertEquals(bw.c15, aw.c15, 1e-3f, "$boneId.c15 at $pose")
			}
		}
	}

	@Test
	fun inversePlacementAffineAndRuntimeTargetCapabilities() {
		val placement = TilePlacement(page = 0, x = 100f, y = 50f, scaleX = 2f, scaleY = 4f, rotation = 90f)
		val inv = assertNotNull(inversePlacementAffine(placement))
		// Forward of (1, 0) scaled (2, 0), rot 90 -> (0, 2), + (100, 50) = (100, 52)
		val lx = inv[0] * 100f + inv[1] * 52f + inv[2]
		val ly = inv[3] * 100f + inv[4] * 52f + inv[5]
		assertTrue(abs(lx - 1f) < 1e-5f)
		assertTrue(abs(ly - 0f) < 1e-5f)
		assertNull(inversePlacementAffine(placement.copy(scaleX = 0f)))

		val ir = RigIR(
			canvas = Canvas(100f, 100f),
			parameters = listOf(Parameter("B", "B", 0f, 1f, 0f, blend = true, repeat = true)),
			deformers = listOf(Deformer.Warp("w", "w", null, null, 1, 1, bilinear = true, lattice = null)),
			meshes = listOf(
				Mesh("m", "m", null, blend = ColorBlend.OVERLAY, invertMask = true, geometry = null, offsets = null, multiply = Rgb(0.5f, 1f, 1f)),
			),
			parts = listOf(Part("p", "p", emptyList(), groupMode = GroupMode.ISOLATED)),
		)
		val unsupported30 = ir.unsupportedFeaturesInUse(RuntimeTarget.Cubism30)
		assertTrue(RuntimeFeature.WarpQuadTransform in unsupported30)
		assertTrue(RuntimeFeature.ReversedMask in unsupported30)
		assertTrue(RuntimeFeature.BlendShapeParameters in unsupported30)
		assertTrue(RuntimeFeature.MultiplyColor in unsupported30)
		assertTrue(RuntimeFeature.ExtendedBlendModes in unsupported30)
		assertTrue(RuntimeFeature.PartComposite in unsupported30)
		assertFalse(RuntimeFeature.ParameterRepeat in unsupported30)
		assertFalse(RuntimeFeature.ScreenColor in unsupported30)
		assertEquals(emptySet(), ir.unsupportedFeaturesInUse(RuntimeTarget.Cubism53))
		assertEquals(emptySet(), ir.unsupportedFeaturesInUse(RuntimeTarget.NoTarget))
		assertEquals("5.0", RuntimeTarget.Ayagami.cubismLevelText())
	}

	@Test
	fun parameterDeleteRetainsUnboundDeformersNonZeroOffsetsAndInfluenceIntensity() {
		val p = Parameter("P", "P", -1f, 1f, 0f)
		val outerWarp = Deformer.Warp(
			id = "wOuter",
			name = "Outer",
			parent = null,
			part = null,
			rows = 1,
			columns = 1,
			bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(100f, 50f, 300f, 50f, 100f, 250f, 300f, 250f))),
		)
		val innerRest = Floats.values(0.2f, 0.1f, 0.8f, 0.1f, 0.2f, 0.9f, 0.8f, 0.9f)
		val innerMoved = Floats.values(0.3f, 0.2f, 0.9f, 0.2f, 0.3f, 1.0f, 0.9f, 1.0f)
		val innerWarp = Deformer.Warp(
			id = "wInner",
			name = "Inner",
			parent = "wOuter",
			part = null,
			rows = 1,
			columns = 1,
			bilinear = true,
			lattice = KeyGrid(
				listOf(KeyAxis("P", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), LatticePoints(innerMoved)),
					KeyCell(Ints.values(1), LatticePoints(innerRest)),
					KeyCell(Ints.values(2), LatticePoints(innerMoved)),
				),
			),
		)
		val rot = Deformer.Rotation(
			id = "rSole",
			name = "Rot",
			parent = null,
			part = null,
			baseAngle = 15f,
			pivot = KeyGrid(
				listOf(KeyAxis("P", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(40f, 60f, -20f, 1f)),
					KeyCell(Ints.values(1), Pivot(40f, 60f, 10f, 1.5f)),
					KeyCell(Ints.values(2), Pivot(40f, 60f, 35f, 1f)),
				),
			),
		)
		val unitMesh = MeshGeometry(
			Floats.values(0.25f, 0.25f, 0.75f, 0.25f, 0.5f, 0.75f),
			Floats.values(0f, 0f, 1f, 0f, 0.5f, 1f),
			Ints.values(0, 1, 2),
		)
		val childMesh = Mesh("mChild", "Child", parent = "wInner", geometry = unitMesh, offsets = null)
		val rotChild = Mesh("mRotChild", "RotChild", parent = "rSole", geometry = unitMesh, offsets = null)
		val nonZeroOffsetMesh = Mesh(
			id = "mOffset",
			name = "Offset",
			parent = null,
			geometry = unitMesh,
			offsets = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(3f, -2f, 0f, 0f, 1f, 4f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(9f, 9f, 0f, 0f, 0f, 0f))),
				),
			),
			influences = listOf(
				DeformInfluence(
					source = InfluenceSource.DeformerChain("rSole"),
					weights = Floats.values(1f, 1f, 1f),
					intensity = 0.8f,
					intensityChannels = listOf(
						KeyGrid(
							listOf(KeyAxis("P", Floats.values(0f, 1f))),
							listOf(
								KeyCell(Ints.values(0), ChannelValue.Scalar(0.5f)),
								KeyCell(Ints.values(1), ChannelValue.Scalar(1.0f)),
							),
						),
					),
				),
			),
		)
		val zeroOffsetMesh = Mesh(
			id = "mZero",
			name = "Zero",
			parent = null,
			geometry = unitMesh,
			offsets = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(5f, 0f, 0f, 0f, 0f, 0f))),
				),
			),
		)
		val nonRestBone = Bone(
			id = "bMoved",
			name = "Moved",
			parent = null,
			restX = 10f,
			restY = 20f,
			restAngle = 0f,
			length = 15f,
			pivot = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(10f, 20f, 12f, 1.25f)),
					KeyCell(Ints.values(1), Pivot(10f, 20f, 45f, 1f)),
				),
			),
		)
		val restBone = Bone(
			id = "bRest",
			name = "Rest",
			parent = null,
			restX = 10f,
			restY = 20f,
			restAngle = 0f,
			length = 15f,
			pivot = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(10f, 20f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(10f, 20f, 30f, 1f)),
				),
			),
		)

		val ir = RigIR(
			canvas = Canvas(400f, 400f),
			parameters = listOf(p),
			deformers = listOf(outerWarp, innerWarp, rot),
			meshes = listOf(childMesh, rotChild, nonZeroOffsetMesh, zeroOffsetMesh),
			bones = listOf(nonRestBone, restBone),
		)
		val beforeEval = IrDeformationEvaluator.evaluate(ir, mapOf("P" to 0f))
		val deleted = ir.withParameterDeleted("P")
		val afterEval = IrDeformationEvaluator.evaluate(deleted, emptyMap())

		val keptInner = deleted.deformers.single { it.id == "wInner" } as Deformer.Warp
		val keptLattice = assertNotNull(keptInner.lattice)
		assertTrue(keptLattice.axes.isEmpty())
		assertEquals(innerRest, keptLattice.cells.single().form.points)

		val keptRot = deleted.deformers.single { it.id == "rSole" } as Deformer.Rotation
		val keptPivot = assertNotNull(keptRot.pivot)
		assertTrue(keptPivot.axes.isEmpty())
		assertEquals(Pivot(40f, 60f, 10f, 1.5f), keptPivot.cells.single().form)

		for (meshId in listOf("mChild", "mRotChild", "mOffset", "mZero")) {
			val expectedPos = beforeEval.worldPositions.getValue(meshId)
			val actualPos = assertNotNull(afterEval.worldPositions[meshId], "$meshId disappeared after deleting sole parameter")
			assertEquals(expectedPos.size, actualPos.size)
			for (i in expectedPos.indices) {
				assertEquals(expectedPos[i], actualPos[i], 1e-4f, "$meshId[$i]")
			}
		}

		val keptOffsetMesh = deleted.meshes.single { it.id == "mOffset" }
		val keptOffsets = assertNotNull(keptOffsetMesh.offsets)
		assertTrue(keptOffsets.axes.isEmpty())
		assertEquals(0.4f, keptOffsetMesh.influences.single().intensity, 1e-5f)
		assertTrue(keptOffsetMesh.influences.single().intensityChannels.isEmpty())

		assertNull(deleted.meshes.single { it.id == "mZero" }.offsets)
		assertNotNull(deleted.bones.single { it.id == "bMoved" }.pivot)
		assertTrue(deleted.bones.single { it.id == "bMoved" }.pivot!!.axes.isEmpty())
		assertNull(deleted.bones.single { it.id == "bRest" }.pivot)
	}
}
