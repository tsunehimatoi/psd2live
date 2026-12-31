package io.github.psd2live.rig.eval

import io.github.psd2live.core.RigGeometryTools
import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.Glue
import io.github.psd2live.format.model.GluePair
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
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.rig.live.CompiledRig
import io.github.psd2live.rig.live.EvaluationGraph
import io.github.psd2live.rig.live.LiveParameterBus
import io.github.psd2live.rig.live.ParameterSlotTable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every evaluator of the app on a mesh that rests in canvas pixels under a large warp, as rigs imported from `.cmo3`
 * do: the pixels its keys take away must not leave their rounding on the 0..1 coordinate. Checked against the same
 * sum in double precision.
 */
class CanvasRestPrecisionTest {
	private val rest = FloatArray(18) { if (it % 2 == 0) 2000.37f + 13.71f * (it / 2) else 4500.61f - 27.33f * (it / 2) }

	/** Offsets taking [rest] to made-up places in 0..1; [seed] picks the places. */
	private fun offsets(seed: Int) = FloatArray(rest.size) { k -> (0.1373f * (seed + 1) * (k + 3) + 0.0719f * k) % 1f - rest[k] }

	/** At -1, 0 and 1 of A. */
	private val keys = List(3, ::offsets)
	private val target = offsets(40)
	private val default = 0.37f

	private val rig = RigIR(
		canvas = Canvas(5000f, 6000f),
		parameters = listOf(Parameter("A", "A", -1f, 1f, default), Parameter("S", "S", 0f, 1f, 0f, blend = true)),
		// A lattice 2600 x 3000 px large.
		deformers = listOf(
			Deformer.Warp(
				"W", "W", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
				lattice = KeyGrid.single(LatticePoints(Floats.values(500f, 1200f, 3100f, 1200f, 500f, 4200f, 3100f, 4200f))),
			),
		),
		meshes = listOf(
			Mesh(
				"M", "M", "W", geometry = geometry(rest),
				offsets = KeyGrid(listOf(KeyAxis("A", Floats.values(-1f, 0f, 1f))), keys.mapIndexed { i, key -> KeyCell(Ints.values(i), MeshOffsets(Floats.of(key))) }),
				shapes = listOf(BlendBinding("S", Floats.values(0f, 1f), 0, listOf(null, MeshShape(Floats.of(target), 500f, 1f, Rgb.White, Rgb.Black)))),
			),
			Mesh("Glued", "Glued", null, geometry = geometry(FloatArray(rest.size) { 100f }), offsets = null),
		),
		glues = listOf(Glue("G", "M", "Glued", List(rest.size / 2) { GluePair(it, it, 0f, 1f) }, intensity = 1f)),
	)

	private fun geometry(positions: FloatArray) = MeshGeometry(Floats.of(positions), Floats.wrap(FloatArray(positions.size)), Ints.values(0, 1, 2))

	private fun exactOffset(a: Float, k: Int): Double {
		val low = if (a < 0f) 0 else 1
		val t = a.toDouble() - (low - 1)
		return keys[low][k] * (1 - t) + keys[low + 1][k] * t
	}

	private fun exact(a: Float, s: Float, k: Int): Double {
		val coordinate = rest[k] + exactOffset(a, k) + s.toDouble() * (target[k] - exactOffset(default, k))
		return if (k % 2 == 0) 500 + 2600 * coordinate else 1200 + 3000 * coordinate
	}

	private fun eachPose(check: (a: Float, s: Float) -> Unit) {
		for ((a, s) in listOf(default to 0f, -0.71f to 0f, 0.52f to 0f, default to 1f, 0f to 0.63f, -0.71f to 0.8f)) check(a, s)
	}

	private fun assertClose(got: FloatArray, a: Float, s: Float, label: String) {
		for (k in got.indices) {
			val error = abs(got[k] - exact(a, s, k))
			assertTrue(error <= 0.01, "$label at A=$a S=$s: coordinate $k is ${got[k]}, $error px from ${exact(a, s, k)}")
		}
	}

	@Test
	fun cpuEvaluator() {
		val model = RigIrMapper.fromIr(rig)
		eachPose { a, s ->
			val geometry = CpuDeformationEvaluator().evaluate(model, mapOf(ParameterId("A") to a, ParameterId("S") to s))
			for (mesh in listOf("M", "Glued")) {
				val points = geometry.worldPositions.getValue(DrawableId(mesh))
				assertClose(FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] }, a, s, mesh)
			}
		}
	}

	@Test
	fun liveGraph() {
		val table = ParameterSlotTable.fromRig(rig)
		val compiled = CompiledRig.compile(rig, table)
		val graph = EvaluationGraph.fromRig(rig, table, enableBuiltInPhysics = false)
		val bus = LiveParameterBus(table)
		eachPose { a, s ->
			bus.applyAuthoredMap(mapOf("A" to a, "S" to s), resetUnspecifiedToDefault = true)
			graph.evaluate(bus, compiled)
			val points = FloatArray(rest.size)
			for (mesh in listOf("M", "Glued")) {
				compiled.copyMeshWorldVertices(compiled.meshSlotOf(mesh), points)
				assertClose(points, a, s, mesh)
			}
		}
	}

	/** The outline the canvas draws over the art. */
	@Test
	fun geometryTools() {
		val model = RigIrMapper.fromIr(rig)
		eachPose { a, s ->
			val local = RigGeometryTools.geometry(model, "mesh", "M", mapOf("A" to a, "S" to s)).points
			assertClose(FloatArray(local.size) { if (it % 2 == 0) 500 + 2600 * local[it] else 1200 + 3000 * local[it] }, a, s, "outline")
			val shaped = RigGeometryTools.blendOffset(model, "mesh", "M", mapOf("A" to a, "S" to s))
			for (k in shaped.indices) {
				val want = s.toDouble() * (target[k] - exactOffset(default, k))
				assertTrue(abs(shaped[k] - want) <= 1e-6, "shape offset $k at S=$s is ${shaped[k]}, not $want")
			}
		}
	}
}
