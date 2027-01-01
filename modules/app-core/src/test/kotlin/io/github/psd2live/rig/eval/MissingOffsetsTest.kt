/**
 * Verifies meshes without offsets remain at rest in both the CPU editor evaluator and live graph,
 * including missing/empty key cells, default poses outside keys, and unkeyed influences.
 */
package io.github.psd2live.rig.eval

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Floats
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

/** Where a mesh has no offsets its vertices are at rest, in the evaluator of the editor and in the live graph alike. */
class MissingOffsetsTest {
	private val rest = FloatArray(6) { 1000f + 100f * it }
	private val moved = FloatArray(6) { 310.25f - 97.5f * it }
	private val target = FloatArray(6) { 0.5f * moved[5 - it] }

	private fun check(points: FloatArray, label: String, want: (Int) -> Double) {
		for (k in points.indices) assertTrue(abs(points[k] - want(k)) <= 0.002, "$label: coordinate $k is ${points[k]}, not ${want(k)}")
	}

	/** The vertices of the mesh "M" on the canvas. */
	private fun inEditor(ir: RigIR, pose: Map<String, Float>): FloatArray {
		val points = CpuDeformationEvaluator().evaluate(RigIrMapper.fromIr(ir), pose.mapKeys { ParameterId(it.key) }).worldPositions.getValue(DrawableId("M"))
		return FloatArray(points.size) { if (it % 2 == 0) points[it] else -points[it] }
	}

	private fun inLiveGraph(ir: RigIR, pose: Map<String, Float>): FloatArray {
		val table = ParameterSlotTable.fromRig(ir)
		val compiled = CompiledRig.compile(ir, table)
		val bus = LiveParameterBus(table).apply { applyAuthoredMap(pose, resetUnspecifiedToDefault = true) }
		EvaluationGraph.fromRig(ir, table, enableBuiltInPhysics = false).evaluate(bus, compiled)
		return FloatArray(rest.size).also { compiled.copyMeshWorldVertices(compiled.meshSlotOf("M"), it) }
	}

	private fun mesh(positions: FloatArray, offsets: KeyGrid<MeshOffsets>?) =
		Mesh("M", "M", null, geometry = MeshGeometry(Floats.of(positions), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)), offsets = offsets)

	private fun cell(at: Int, share: Float) = KeyCell(Ints.values(at), MeshOffsets(Floats.wrap(FloatArray(6) { share * moved[it] })))

	/** A mesh with a blend shape, which takes back the offsets of the [default] pose: [share] of [moved] at a value of A. */
	private fun checkGrid(label: String, default: Float, grid: KeyGrid<MeshOffsets>?, values: List<Float>, share: (Float) -> Double) {
		val shape = MeshShape(Floats.of(target), 500f, 1f, Rgb.White, Rgb.Black)
		val ir = RigIR(
			canvas = Canvas(2000f, 2000f),
			parameters = listOf(Parameter("A", "A", -1f, 1f, default), Parameter("S", "S", 0f, 1f, 0f, blend = true)),
			meshes = listOf(mesh(rest, grid).copy(shapes = listOf(BlendBinding("S", Floats.values(0f, 1f), 0, listOf(null, shape))))),
		)
		for (a in values) for (s in listOf(0f, 0.7f, 1f)) {
			val pose = mapOf("A" to a, "S" to s)
			val want = { k: Int -> rest[k] + share(a) * moved[k] + s * (target[k] - share(default) * moved[k]) }
			check(inEditor(ir, pose), "$label, editor at $pose", want)
			check(inLiveGraph(ir, pose), "$label, live graph at $pose", want)
		}
	}

	@Test
	fun keysThatAreMissingOrEmpty() {
		val axis = listOf(KeyAxis("A", Floats.values(-1f, 0f, 1f)))
		val values = listOf(-1f, -0.25f, 0f, 0.6f, 1f)
		val aroundRest = { a: Float -> if (a < 0f) -a.toDouble() else -2.0 * a }
		val missing = KeyGrid(axis, listOf(cell(0, 1f), cell(2, -2f)))
		checkGrid("missing key", 0f, missing, values, aroundRest)
		checkGrid("missing key, default between two", 0.5f, missing, values, aroundRest)
		checkGrid("empty key", 0f, KeyGrid(axis, listOf(cell(0, 1f), KeyCell(Ints.values(1), MeshOffsets(Floats.Empty)), cell(2, -2f))), values, aroundRest)
		checkGrid("no keys", 0f, null, values) { 0.0 }
	}

	@Test
	fun aDefaultPoseOutsideTheKeys() {
		val grid = KeyGrid(listOf(KeyAxis("A", Floats.values(0.5f, 1f))), listOf(cell(0, 1f), cell(1, -2f)))
		checkGrid("default outside the keys", 0f, grid, listOf(0.5f, 0.75f, 1f)) { a -> if (a < 0.5f) 0.0 else 1 - 6 * (a - 0.5) }
	}

	/**
	 * Without keys of its own an influence moves the vertices from the place it has for them, or else from that of the
	 * mesh. The live graph has no influences.
	 */
	@Test
	fun influencesWithoutKeys() {
		val rest = floatArrayOf(0.25f, 0.5f, 0.5f, 0.25f, 0.75f, 0.75f)
		val own = floatArrayOf(0.1f, 0.2f, 0.9f, 0.3f)
		fun case(label: String, vertices: IntArray, weights: FloatArray, places: FloatArray?, from: FloatArray) {
			val influence = DeformInfluence(InfluenceSource.DeformerChain("W"), Floats.of(weights), InfluenceBlendMode.WEIGHTED_SUM, Ints.of(vertices), 1f, sourceRestPositions = places?.let(Floats::of))
			val warp = Deformer.Warp(
				"W", "W", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
				lattice = KeyGrid.single(LatticePoints(Floats.values(500f, 1200f, 3100f, 1200f, 500f, 4200f, 3100f, 4200f))),
			)
			val ir = RigIR(canvas = Canvas(5000f, 6000f), parameters = emptyList(), deformers = listOf(warp), meshes = listOf(mesh(rest, null).copy(influences = listOf(influence))))
			check(inEditor(ir, emptyMap()), label) { k ->
				val entry = if (vertices.isEmpty()) k / 2 else vertices.indexOf(k / 2)
				if (entry < 0) return@check rest[k].toDouble()
				val at = from[entry * 2 + k % 2].toDouble()
				rest[k] + weights[entry] * ((if (k % 2 == 0) 500 + 2600 * at else 1200 + 3000 * at) - rest[k])
			}
		}
		case("painted on the mesh", intArrayOf(), floatArrayOf(0f, 0.4f, 1f), null, rest)
		case("some vertices of the mesh", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), null, floatArrayOf(0.75f, 0.75f, 0.25f, 0.5f))
		case("vertices with places of their own", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), own, own)
		case("a place for the first one only", intArrayOf(2, 0), floatArrayOf(0.4f, 1f), own.copyOf(2), floatArrayOf(0.1f, 0.2f, 0.25f, 0.5f))
	}
}
