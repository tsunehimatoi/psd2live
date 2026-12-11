package io.github.psd2live.rig.live

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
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
import io.github.psd2live.format.model.Physics
import io.github.psd2live.format.model.PhysicsGroup
import io.github.psd2live.format.model.PhysicsInput
import io.github.psd2live.format.model.PhysicsNormalization
import io.github.psd2live.format.model.PhysicsOutput
import io.github.psd2live.format.model.PhysicsSegment
import io.github.psd2live.format.model.PhysicsSource
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.RenderGroup
import io.github.psd2live.format.model.RenderMesh
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EvaluationPerformanceTest {
	@Test
	fun evaluates200ParametersWithZeroAllocationsAndSubMillisecondLatency() {
		val paramCount = 200
		val parameters = List(paramCount) { i ->
			Parameter(
				id = "Param_$i",
				name = "Param $i",
				min = -1f,
				max = 1f,
				default = 0f,
				blend = i >= 160,
			)
		}

		// Build 20 physics groups (chained across 40 parameters) + 40 meshes + 20 deformers + links.
		val physicsGroups = List(20) { g ->
			val inIdx = g * 2
			val outIdx = g * 2 + 1
			PhysicsGroup(
				id = "phys_$g",
				name = "phys $g",
				inputs = listOf(PhysicsInput("Param_$inIdx", 100f, PhysicsSource.ANGLE, false)),
				outputs = listOf(PhysicsOutput("Param_$outIdx", 1, 1.5f, 100f, PhysicsSource.ANGLE, false)),
				segments = listOf(PhysicsSegment(10f, 0.9f, 0.9f, 1.2f), PhysicsSegment(10f, 0.85f, 0.85f, 1.4f)),
				normalization = PhysicsNormalization(-1f, 0f, 1f, -10f, 0f, 10f),
			)
		}

		val deformers = ArrayList<Deformer>(20)
		for (d in 0 until 20) {
			val pId = "Param_${40 + d}"
			if (d % 2 == 0) {
				deformers.add(
					Deformer.Warp(
						id = "warp_$d",
						name = "warp $d",
						parent = null,
						part = null,
						rows = 1,
						columns = 1,
						bilinear = true,
						lattice = KeyGrid(
							listOf(KeyAxis(pId, Floats.values(-1f, 1f))),
							listOf(
								KeyCell(Ints.values(0), LatticePoints(Floats.values(-10f, 0f, 90f, 0f, -10f, 100f, 90f, 100f))),
								KeyCell(Ints.values(1), LatticePoints(Floats.values(10f, 0f, 110f, 0f, 10f, 100f, 110f, 100f))),
							),
						),
					),
				)
			} else {
				deformers.add(
					Deformer.Rotation(
						id = "rot_$d",
						name = "rot $d",
						parent = "warp_${d - 1}",
						part = null,
						baseAngle = 0f,
						pivot = KeyGrid(
							listOf(KeyAxis(pId, Floats.values(-1f, 1f))),
							listOf(
								KeyCell(Ints.values(0), Pivot(0.5f, 0.5f, -15f, 1f)),
								KeyCell(Ints.values(1), Pivot(0.5f, 0.5f, 15f, 1f)),
							),
						),
					),
				)
			}
		}

		val meshes = List(40) { m ->
			val pId = "Param_${60 + m}"
			val blendId = "Param_${160 + m}"
			Mesh(
				id = "mesh_$m",
				name = "mesh $m",
				parent = if (m < 20) deformers[m].id else null,
				geometry = MeshGeometry(
					Floats.values(0f, 0f, 10f, 0f, 10f, 10f, 0f, 10f),
					Floats.values(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f),
					Ints.values(0, 1, 2, 0, 2, 3),
				),
				offsets = KeyGrid(
					listOf(KeyAxis(pId, Floats.values(-1f, 1f))),
					listOf(
						KeyCell(Ints.values(0), MeshOffsets(Floats.values(-1f, 0f, -1f, 0f, -1f, 0f, -1f, 0f))),
						KeyCell(Ints.values(1), MeshOffsets(Floats.values(1f, 0f, 1f, 0f, 1f, 0f, 1f, 0f))),
					),
				),
				channels = mapOf(
					Channel.OPACITY to KeyGrid(
						listOf(KeyAxis(pId, Floats.values(-1f, 1f))),
						listOf(
							KeyCell(Ints.values(0), ChannelValue.Scalar(0.5f)),
							KeyCell(Ints.values(1), ChannelValue.Scalar(1f)),
						),
					),
				),
				shapes = listOf(
					BlendBinding(
						parameter = blendId,
						keys = Floats.values(-1f, 0f, 1f),
						neutralIndex = 1,
						shapes = listOf(
							MeshShape(Floats.values(0f, -1f, 0f, -1f, 0f, -1f, 0f, -1f), 500f, 1f, Rgb.White, Rgb.Black),
							null,
							MeshShape(Floats.values(0f, 1f, 0f, 1f, 0f, 1f, 0f, 1f), 500f, 1f, Rgb.White, Rgb.Black),
						),
					),
				),
			)
		}

		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = parameters,
			deformers = deformers,
			meshes = meshes,
			physics = Physics(physicsGroups, fps = 60f),
			renderRoot = RenderGroup(null, RigIR.DEFAULT_DRAW_ORDER, meshes.map { RenderMesh(it.id) }),
		)

		val links = buildList {
			for (i in 100 until 159) {
				add(EvaluationGraph.ParameterLinkOp.LinearLink("Param_$i", "Param_${i + 1}", scale = 0.5f))
			}
			for (i in 101 until 160) {
				add(EvaluationGraph.ParameterLinkOp.ClampConstraint("Param_$i", -0.8f, 0.8f))
			}
		}

		val table = ParameterSlotTable.fromRig(ir)
		val bus = LiveParameterBus(table)
		val rig = CompiledRig.compile(ir, table)
		val graph = EvaluationGraph.fromRig(
			ir = ir,
			parameterSlots = table,
			enableBuiltInPhysics = true,
			links = links,
			motionHook = EvaluationGraph.MotionHook { b, _, dt ->
				val next = b.drivenValues[0] + dt * 5f
				b.writeDriven(0, if (next > 1f) -1f else next)
			},
		)

		// Warmup JIT.
		repeat(500) { idx ->
			bus.setAuthored(0, ((idx % 200) - 100) / 100f)
			graph.evaluate(bus, rig, 1f / 60f)
		}

		val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
		val tid = Thread.currentThread().threadId()
		val measureAlloc = bean != null && bean.isThreadAllocatedMemorySupported && bean.isThreadAllocatedMemoryEnabled

		val iterations = 2000
		val allocBefore = if (measureAlloc) bean.getThreadAllocatedBytes(tid) else 0L
		val startNs = System.nanoTime()
		for (i in 0 until iterations) {
			bus.authoredValues[0] = ((i % 200) - 100) / 100f
			graph.evaluate(bus, rig, 1f / 60f)
		}
		val elapsedNs = System.nanoTime() - startNs
		val allocAfter = if (measureAlloc) bean.getThreadAllocatedBytes(tid) else 0L

		val avgMs = (elapsedNs.toDouble() / iterations) / 1_000_000.0
		assertTrue(avgMs < 1.0, "Expected sub-millisecond evaluation for 200 parameters, actual avg=${avgMs}ms")
		if (measureAlloc) {
			assertEquals(0L, allocAfter - allocBefore, "Expected 0 bytes allocated during hot-path evaluation")
		}
	}
}
