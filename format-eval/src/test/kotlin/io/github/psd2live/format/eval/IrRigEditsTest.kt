package io.github.psd2live.format.eval

import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.ColorBlend
import io.github.psd2live.format.model.Composite
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.ParameterNode
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Pivot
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
		assertTrue(RuntimeFeature.ParameterRepeat in unsupported30)
		assertFalse(RuntimeFeature.ScreenColor in unsupported30)
		assertEquals(emptySet(), ir.unsupportedFeaturesInUse(RuntimeTarget.Cubism53))
		assertEquals(emptySet(), ir.unsupportedFeaturesInUse(RuntimeTarget.NoTarget))
		assertEquals("5.0", RuntimeTarget.Ayagami.cubismLevelText())
	}
}
