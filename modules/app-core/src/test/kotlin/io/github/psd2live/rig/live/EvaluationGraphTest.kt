/**
 * Verifies [EvaluationGraph] topological sorting, cycle handling, stage order, built-in clip
 * and pendulum hooks, and parity between [CompiledRig] and the IR geometry evaluator.
 */
package io.github.psd2live.rig.live

import io.github.psd2live.core.IrGeometryEvaluator
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.BlendLimit
import io.github.psd2live.format.model.BlendLimitPoint
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.Clip
import io.github.psd2live.format.model.Curve
import io.github.psd2live.format.model.CurveSegment
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.ExpressionBlend
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GluePair
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyAxis
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.LatticePoints
import io.github.psd2live.format.model.LatticeShape
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Parameter
import io.github.psd2live.format.model.Part
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.PivotShape
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EvaluationGraphTest {
	@Test
	fun topologicalSortOrdersLinksAndConstraintsDeterministically() {
		val table = ParameterSlotTable.fromParameters(
			listOf(
				Parameter("A", "A", -10f, 10f, 0f),
				Parameter("B", "B", -10f, 10f, 0f),
				Parameter("C", "C", -10f, 10f, 0f),
				Parameter("D", "D", -10f, 10f, 0f, keys = Floats.values(-10f, 0f, 5f, 10f)),
			),
		)
		val bus = LiveParameterBus(table)

		// Intentionally declared in reverse causal order: C reads B, constraint clamps B, B reads A.
		val graph = EvaluationGraph.builder(table)
			.addLink(EvaluationGraph.ParameterLinkOp.LinearLink("B", "C", scale = 2f))
			.addLink(EvaluationGraph.ParameterLinkOp.ClampConstraint("B", min = -4f, max = 4f))
			.addLink(EvaluationGraph.ParameterLinkOp.LinearLink("A", "B", scale = 1f))
			.addLink(EvaluationGraph.ParameterLinkOp.WeightedSumLink("D", listOf(EvaluationGraph.WeightedSource("C", 0.5f), EvaluationGraph.WeightedSource("A", 0.5f))))
			.addLink(EvaluationGraph.ParameterLinkOp.SnapToKeysConstraint("D"))
			.build()

		bus.setAuthored("A", 6f)
		graph.evaluate(bus, dt = 1f / 60f)

		// A = 6 -> B = clamp(6, -4..4) = 4 -> C = 2*4 = 8 -> D = snap(0.5*8 + 0.5*6 = 7 -> nearest key 5).
		assertEquals(6f, bus.drivenValues[table.slotOf("A")], 1e-5f)
		assertEquals(4f, bus.drivenValues[table.slotOf("B")], 1e-5f)
		assertEquals(8f, bus.drivenValues[table.slotOf("C")], 1e-5f)
		assertEquals(5f, bus.drivenValues[table.slotOf("D")], 1e-5f)
	}

	@Test
	fun cycleDetectionThrowsOrBreaksDeterministically() {
		val table = ParameterSlotTable.fromParameters(
			listOf(
				Parameter("P1", "P1", -10f, 10f, 0f),
				Parameter("P2", "P2", -10f, 10f, 0f),
			),
		)
		val cyclicLinks = listOf(
			EvaluationGraph.ParameterLinkOp.LinearLink("P1", "P2", scale = 1f),
			EvaluationGraph.ParameterLinkOp.LinearLink("P2", "P1", scale = 1f),
		)
		assertFailsWith<IllegalArgumentException> {
			EvaluationGraph.compile(table, links = cyclicLinks, cyclePolicy = EvaluationGraph.CyclePolicy.THROW)
		}

		val broken = EvaluationGraph.compile(
			table,
			links = cyclicLinks,
			cyclePolicy = EvaluationGraph.CyclePolicy.BREAK_DETERMINISTICALLY,
		)
		assertTrue(broken.hasLinkCycle)
		assertEquals(2, broken.compiledOpCount)
	}

	@Test
	fun pipelineStageOrderRespectsHooksLocksAndConstraints() {
		val table = ParameterSlotTable.fromParameters(
			listOf(
				Parameter("In", "In", -10f, 10f, 2f),
				Parameter("MotionOut", "MotionOut", -10f, 10f, 0f),
				Parameter("PhysOut", "PhysOut", -10f, 10f, 0f),
				Parameter("Linked", "Linked", -10f, 10f, 0f),
				Parameter("Locked", "Locked", -10f, 10f, 3f),
			),
		)
		val bus = LiveParameterBus(table)
		val stagesSeen = ArrayList<String>()

		val graph = EvaluationGraph.builder(table)
			.apply {
				motionHook = EvaluationGraph.MotionHook { b, _, _ ->
					stagesSeen.add("motion")
					b.writeDriven(table.slotOf("MotionOut"), 4f)
					b.writeDriven(table.slotOf("Locked"), 9f)
				}
				physicsHook = EvaluationGraph.PhysicsHook { b, _, _ ->
					stagesSeen.add("physics")
					// Reads MotionOut written in stage 2.
					b.writeDriven(table.slotOf("PhysOut"), b.drivenValues[table.slotOf("MotionOut")] * 0.5f)
				}
				outputHook = EvaluationGraph.OutputHook { b, _ ->
					stagesSeen.add("output:${b.drivenValues[table.slotOf("Linked")]}")
				}
			}
			.addLink(EvaluationGraph.ParameterLinkOp.LinearLink("PhysOut", "Linked", scale = 3f, bias = 1f))
			.addLink(EvaluationGraph.ParameterLinkOp.ExpressionDriver("Linked", ExpressionBlend.ADD, value = 1f, weight = 0.5f))
			.build()

		bus.setLocked("Locked", true)
		graph.evaluate(bus, dt = 1f / 60f)

		assertEquals(listOf("motion", "physics", "output:7.5"), stagesSeen)
		assertEquals(4f, bus.drivenValues[table.slotOf("MotionOut")], 1e-5f)
		assertEquals(2f, bus.drivenValues[table.slotOf("PhysOut")], 1e-5f)
		assertEquals(7.5f, bus.drivenValues[table.slotOf("Linked")], 1e-5f)
		assertEquals(3f, bus.drivenValues[table.slotOf("Locked")], 1e-5f)
	}

	@Test
	fun builtInClipAndPendulumHooksDriveBus() {
		val table = ParameterSlotTable.fromParameters(
			listOf(
				Parameter("HeadX", "HeadX", -30f, 30f, 0f),
				Parameter("HairMid", "HairMid", -1f, 1f, 0f),
				Parameter("HairTip", "HairTip", -1f, 1f, 0f),
			),
		)
		val clip = Clip(
			id = "nod",
			name = "nod",
			group = "Idle",
			file = "nod.motion3.json",
			duration = 1f,
			fps = 60f,
			loop = true,
			curves = listOf(
				Curve(
					parameter = "HeadX",
					startTime = 0f,
					startValue = 0f,
					segments = listOf(
						CurveSegment.Linear(0.5f, 30f),
						CurveSegment.Bezier(0.66f, 30f, 0.83f, 0f, 1f, 0f),
					),
				),
			),
		)
		// Group 2 depends on Group 1's output, declared first to test topological group sorting.
		val physics = Physics(
			groups = listOf(
				PhysicsGroup(
					id = "tip",
					name = "tip",
					inputs = listOf(PhysicsInput("HairMid", 100f, PhysicsSource.ANGLE, false)),
					outputs = listOf(PhysicsOutput("HairTip", 1, 1.5f, 100f, PhysicsSource.ANGLE, false)),
					segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
					normalization = PhysicsNormalization(-1f, 0f, 1f, -30f, 0f, 30f),
				),
				PhysicsGroup(
					id = "mid",
					name = "mid",
					inputs = listOf(PhysicsInput("HeadX", 100f, PhysicsSource.ANGLE, false)),
					outputs = listOf(PhysicsOutput("HairMid", 1, 2f, 100f, PhysicsSource.ANGLE, false)),
					segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f)),
					normalization = PhysicsNormalization(-1f, 0f, 1f, -30f, 0f, 30f),
				),
			),
			fps = 60f,
		)

		val bus = LiveParameterBus(table)
		val motion = RigClipMotionHook.compile(clip, table)
		val phys = RigPendulumPhysicsHook.compile(physics, table)
		val graph = EvaluationGraph.builder(table)
			.apply {
				motionHook = motion
				physicsHook = phys
			}
			.build()

		repeat(30) {
			graph.evaluate(bus, dt = 1f / 60f)
		}
		assertEquals(30f, bus.drivenValues[table.slotOf("HeadX")], 0.1f)
		assertTrue(abs(bus.drivenValues[table.slotOf("HairMid")]) > 0.01f)
		assertTrue(abs(bus.drivenValues[table.slotOf("HairTip")]) > 0.001f)
	}

	@Test
	fun compiledRigMatchesIrGeometryEvaluatorAcrossDeformersBlendsGluesAndRenderOrder() {
		val ir = complexTestRig()
		val table = ParameterSlotTable.fromRig(ir)
		val bus = LiveParameterBus(table)
		val rig = CompiledRig.compile(ir, table, negateWorldY = false)
		val graph = EvaluationGraph.fromRig(ir, table, enableBuiltInPhysics = false)

		val poses = listOf(
			mapOf("ParamX" to 0f, "ParamY" to 0f, "ParamBlend" to 0f, "ParamOrder" to 0f),
			mapOf("ParamX" to 0.5f, "ParamY" to -0.5f, "ParamBlend" to 0.75f, "ParamOrder" to 1f),
			mapOf("ParamX" to -1f, "ParamY" to 1f, "ParamBlend" to 1f, "ParamOrder" to 0.25f),
			// Out-of-range ParamX hides gridded deformer/mesh!
			mapOf("ParamX" to 2f, "ParamY" to 0f, "ParamBlend" to 0.5f, "ParamOrder" to 0f),
		)

		IrGeometryEvaluator.open(ir).use { oracle ->
			for (pose in poses) {
				bus.applyAuthoredMap(pose, resetUnspecifiedToDefault = true)
				rig.clearDirtyFlags()
				graph.evaluate(bus, rig, dt = 1f / 60f)

				val expected = oracle.evaluate(pose)
				for (mIdx in 0 until rig.meshCount) {
					val id = rig.meshIdOf(mIdx)
					val expVerts = expected.positions[id]
					if (expVerts == null) {
						assertFalse(rig.meshPoseActive[mIdx], "Expected $id hidden at $pose")
						assertFalse(rig.meshVisible[mIdx], "Expected $id not visible at $pose")
					} else {
						assertTrue(rig.meshPoseActive[mIdx], "Expected $id active at $pose")
						val actualVerts = FloatArray(rig.meshVertexCount[mIdx] * 2)
						rig.copyMeshWorldVertices(mIdx, actualVerts)
						for (k in expVerts.indices) {
							assertEquals(expVerts[k], actualVerts[k], 1e-4f, "Vertex mismatch on $id[$k] at $pose")
						}
						assertEquals(expected.opacity[id]!!, rig.meshOpacity[mIdx], 1e-4f, "Opacity mismatch on $id at $pose")
						assertEquals(expected.drawOrder[id]!!, rig.meshDrawOrder[mIdx], 1e-4f, "DrawOrder mismatch on $id at $pose")
					}
				}
			}
		}

		// Verify dirty flags: evaluating the same pose again without changes produces DIRTY_NONE.
		rig.clearDirtyFlags()
		graph.evaluate(bus, rig, dt = 1f / 60f)
		for (mIdx in 0 until rig.meshCount) {
			assertEquals(CompiledRig.DIRTY_NONE, rig.meshDirtyFlags[mIdx])
		}

		// Verify render order flips when ParamOrder moves from 0 to 1.
		bus.applyAuthoredMap(mapOf("ParamX" to 0f, "ParamY" to 0f, "ParamBlend" to 0f, "ParamOrder" to 0f), true)
		graph.evaluate(bus, rig)
		val orderAt0 = (0 until rig.sortedMeshCount).map { rig.meshIdOf(rig.sortedMeshOrder[it]) }
		bus.applyAuthoredMap(mapOf("ParamX" to 0f, "ParamY" to 0f, "ParamBlend" to 0f, "ParamOrder" to 1f), true)
		graph.evaluate(bus, rig)
		val orderAt1 = (0 until rig.sortedMeshCount).map { rig.meshIdOf(rig.sortedMeshOrder[it]) }
		assertTrue(orderAt0 != orderAt1, "Expected render order to change between ParamOrder=0 and ParamOrder=1")
	}

	private fun complexTestRig(): RigIR {
		val params = listOf(
			Parameter("ParamX", "X", -2f, 2f, 0f),
			Parameter("ParamY", "Y", -1f, 1f, 0f),
			Parameter("ParamBlend", "Blend", 0f, 1f, 0f, blend = true),
			Parameter("ParamOrder", "Order", 0f, 1f, 0f),
		)
		val warp = Deformer.Warp(
			id = "warpRoot",
			name = "warpRoot",
			parent = null,
			part = "p1",
			rows = 1,
			columns = 1,
			bilinear = true,
			lattice = KeyGrid(
				listOf(KeyAxis("ParamX", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), LatticePoints(Floats.values(-20f, 0f, 90f, 0f, -20f, 100f, 90f, 100f))),
					KeyCell(Ints.values(1), LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
					KeyCell(Ints.values(2), LatticePoints(Floats.values(20f, 0f, 120f, 0f, 20f, 100f, 120f, 100f))),
				),
			),
			channels = mapOf(
				Channel.OPACITY to KeyGrid(
					listOf(KeyAxis("ParamY", Floats.values(-1f, 1f))),
					listOf(
						KeyCell(Ints.values(0), ChannelValue.Scalar(0.5f)),
						KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
					),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "ParamBlend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(
						null,
						LatticeShape(Floats.values(0f, -5f, 100f, -5f, 0f, 105f, 100f, 105f), 1f, Rgb.White, Rgb.Black),
					),
				),
			),
		)
		val rot = Deformer.Rotation(
			id = "rotChild",
			name = "rotChild",
			parent = "warpRoot",
			part = "p1",
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("ParamY", Floats.values(-1f, 0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(0.5f, 0.5f, -25f, 0.9f)),
					KeyCell(Ints.values(1), Pivot(0.5f, 0.5f, 0f, 1f)),
					KeyCell(Ints.values(2), Pivot(0.5f, 0.5f, 25f, 1.1f)),
				),
			),
			channels = mapOf(
				Channel.FLIP_X to KeyGrid(
					listOf(KeyAxis("ParamY", Floats.values(-1f, 1f))),
					listOf(
						KeyCell(Ints.values(0), ChannelValue.Flag(true)),
						KeyCell(Ints.values(1), ChannelValue.Flag(false)),
					),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "ParamBlend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, PivotShape(0.5f, 0.5f, 10f, 1.05f, false, false, 1f, Rgb.White, Rgb.Black)),
				),
			),
		)
		val meshA = Mesh(
			id = "meshA",
			name = "meshA",
			parent = "rotChild",
			geometry = MeshGeometry(
				Floats.values(0f, 0f, 10f, 0f, 0f, 10f),
				Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				Ints.values(0, 1, 2),
			),
			offsets = KeyGrid(
				listOf(KeyAxis("ParamX", Floats.values(-1f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(-2f, 0f, 0f, 0f, 0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(2f, 0f, 0f, 0f, 0f, 0f))),
				),
			),
			channels = mapOf(
				Channel.DRAW_ORDER to KeyGrid(
					listOf(KeyAxis("ParamOrder", Floats.values(0f, 1f))),
					listOf(
						KeyCell(Ints.values(0), ChannelValue.Scalar(100f)),
						KeyCell(Ints.values(1), ChannelValue.Scalar(700f)),
					),
				),
			),
			shapes = listOf(
				BlendBinding(
					parameter = "ParamBlend",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(null, MeshShape(Floats.values(0f, 3f, 0f, 3f, 0f, 3f), 100f, 1f, Rgb.White, Rgb.Black)),
					limits = listOf(BlendLimit("ParamOrder", listOf(BlendLimitPoint(0f, 1f), BlendLimitPoint(1f, 0.5f)))),
				),
			),
		)
		val meshB = Mesh(
			id = "meshB",
			name = "meshB",
			parent = null,
			drawOrder = 500f,
			offsets = null,
			geometry = MeshGeometry(
				Floats.values(40f, 40f, 60f, 40f, 40f, 60f),
				Floats.values(0f, 0f, 1f, 0f, 0f, 1f),
				Ints.values(0, 1, 2),
			),
		)
		val part = Part(
			id = "p1",
			name = "p1",
			children = listOf(ChildRef.MeshRef("meshA"), ChildRef.MeshRef("meshB")),
			groupMode = GroupMode.ISOLATED,
		)
		return RigIR(
			canvas = Canvas(100f, 100f),
			parameters = params,
			parts = listOf(part),
			deformers = listOf(rot, warp), // Deliberately child before parent to test topological deformer sorting!
			meshes = listOf(meshA, meshB),
			glues = listOf(Glue("glue0", "meshA", "meshB", listOf(GluePair(1, 0, 0.5f, 0.5f)), intensity = 0.8f)),
			renderRoot = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, listOf(RenderMesh("meshA"), RenderMesh("meshB"))),
		)
	}
}
