package io.github.psd2live.rig

import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.rig.eval.CpuDeformationEvaluator
import io.github.psd2live.rig.live.CompiledRig
import io.github.psd2live.rig.live.EvaluationGraph
import io.github.psd2live.rig.live.LiveParameterBus
import io.github.psd2live.rig.live.ParameterSlotTable
import io.github.psd2live.rig.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import io.github.psd2live.format.model.Deformer as IrDeformer
import io.github.psd2live.format.model.Parameter as IrParameter

/** Collapsed zero-area parent Warp must inherit 0 degrees (not +90) across DeformerCascade, BoneSkinEval, and EvaluationGraph. */
class CollapsedWarpRotationInheritanceTest {
	private val evaluator = CpuDeformationEvaluator()
	private val paramCollapse = ParameterId("Collapse")
	private val warpId = DeformerId("W0")
	private val rotId = DeformerId("R0")
	private val boneId = BoneId("B0")
	private val meshId = DrawableId("M0")

	private fun collapsedWarp() = Deformer.Warp(
		id = warpId,
		name = "W0",
		parent = null,
		partId = null,
		rows = 1,
		columns = 1,
		isQuadTransform = true,
		geometryGrid = KeyformGrid(
			axes = listOf(KeyformAxis(paramCollapse, floatArrayOf(0f, 1f))),
			cells = listOf(
				KeyformCell(intArrayOf(0), WarpLatticeForm(floatArrayOf(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
				KeyformCell(intArrayOf(1), WarpLatticeForm(floatArrayOf(50f, 50f, 50f, 50f, 50f, 50f, 50f, 50f))),
			),
		),
	)

	@Test
	fun deformerCascadeChildRotationInheritsZeroAngle() {
		val model = PuppetModel(
			parameters = listOf(Parameter(paramCollapse, "Collapse", 0f, 1f, 0f)),
			parts = emptyList(),
			deformers = listOf(
				collapsedWarp(),
				Deformer.Rotation(
					id = rotId,
					name = "R0",
					parent = warpId,
					partId = null,
					baseAngle = 0f,
					geometryGrid = KeyformGrid(
						axes = emptyList(),
						cells = listOf(KeyformCell(IntArray(0), RotationPivotForm(0.5f, 0.5f, 0f, 1f))),
					),
				),
			),
			bones = emptyList(),
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "M0",
					parentDeformerId = rotId,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(floatArrayOf(20f, 0f, 0f, 10f, 0f, 0f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2)),
					geometryGrid = null,
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		val verts = evaluator.evaluate(model, mapOf(paramCollapse to 1f)).worldPositions.getValue(meshId)
		assertEquals(70f, verts[0], 1e-4f)
		assertEquals(-50f, verts[1], 1e-4f)
		assertEquals(50f, verts[2], 1e-4f)
		assertEquals(-60f, verts[3], 1e-4f)
	}

	@Test
	fun boneSkinEvalChildBoneInheritsZeroAngle() {
		val model = PuppetModel(
			parameters = listOf(Parameter(paramCollapse, "Collapse", 0f, 1f, 0f)),
			parts = emptyList(),
			deformers = listOf(collapsedWarp()),
			bones = listOf(
				Bone(
					id = boneId,
					name = "B0",
					parent = warpId.raw,
					restX = 0.5f,
					restY = 0.5f,
					restAngle = 0f,
					length = 20f,
				),
			),
			drawables = listOf(
				Drawable(
					id = meshId,
					name = "M0",
					parentDeformerId = null,
					blendMode = BlendMode.Normal,
					maskedBy = emptyList(),
					mesh = DrawableMesh(floatArrayOf(70f, 50f, 50f, 60f, 50f, 50f), floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2)),
					geometryGrid = null,
					influences = listOf(
						DeformInfluence(InfluenceSource.Bone(boneId), floatArrayOf(1f, 1f, 1f), InfluenceBlendMode.SKIN_LBS),
					),
				),
			),
			rootChildren = listOf(OrgChild.Drawable(meshId)),
			rootPartId = null,
		)

		val verts = evaluator.evaluate(model, mapOf(paramCollapse to 1f)).worldPositions.getValue(meshId)
		assertEquals(70f, verts[0], 1e-4f)
		assertEquals(-50f, verts[1], 1e-4f)
		assertEquals(50f, verts[2], 1e-4f)
		assertEquals(-60f, verts[3], 1e-4f)
	}

	@Test
	fun evaluationGraphChildRotationInheritsZeroAngle() {
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(IrParameter("Collapse", "Collapse", 0f, 1f, 0f)),
			deformers = listOf(
				IrDeformer.Warp(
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
				),
				IrDeformer.Rotation(
					id = "R0",
					name = "R0",
					parent = "W0",
					part = null,
					baseAngle = 0f,
					pivot = KeyGrid(
						emptyList(),
						listOf(KeyCell(Ints.Empty, Pivot(0.5f, 0.5f, 0f, 1f))),
					),
				),
			),
			meshes = listOf(
				Mesh(
					id = "M0",
					name = "M0",
					parent = "R0",
					geometry = MeshGeometry(
						positions = Floats.values(20f, 0f, 0f, 10f, 0f, 0f),
						uvs = Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
						indices = Ints.values(0, 1, 2),
					),
					offsets = null,
				),
			),
		)

		val table = ParameterSlotTable.fromParameters(ir.parameters)
		val bus = LiveParameterBus(table)
		val compiled = CompiledRig.compile(ir, table, negateWorldY = true)
		val graph = EvaluationGraph.compile(table)
		bus.setAuthored("Collapse", 1f)
		graph.evaluate(bus, compiled)

		val verts = FloatArray(6)
		compiled.copyMeshWorldVertices(0, verts)
		assertEquals(70f, verts[0], 1e-4f)
		assertEquals(-50f, verts[1], 1e-4f)
		assertEquals(50f, verts[2], 1e-4f)
		assertEquals(-60f, verts[3], 1e-4f)
	}
}
