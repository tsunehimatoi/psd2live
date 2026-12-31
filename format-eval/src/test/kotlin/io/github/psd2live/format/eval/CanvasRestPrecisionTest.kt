package io.github.psd2live.format.eval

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
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Rigs imported from `.cmo3` rest in canvas pixels under a warp too, so each key takes away nearly all of the rest.
 * Those pixels must not leave their rounding on the 0..1 coordinate the warp then scales up by its size. Checked
 * against the same sums in double precision.
 */
class CanvasRestPrecisionTest {
	private val rest = FloatArray(18) { if (it % 2 == 0) 2000.37f + 13.71f * (it / 2) else 4500.61f - 27.33f * (it / 2) }

	/** A lattice 2600 x 3000 px large. */
	private val warp = Deformer.Warp(
		"W", "W", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
		lattice = KeyGrid.single(LatticePoints(Floats.values(500f, 1200f, 3100f, 1200f, 500f, 4200f, 3100f, 4200f))),
	)

	private fun inWarp(k: Int, coordinate: Double) = if (k % 2 == 0) 500 + 2600 * coordinate else 1200 + 3000 * coordinate

	/** Offsets taking [rest] to made-up places in 0..1; [seed] picks the places. */
	private fun offsets(seed: Int) = FloatArray(rest.size) { k -> (0.1373f * (seed + 1) * (k + 3) + 0.0719f * k) % 1f - rest[k] }

	private fun grid(vararg axes: KeyAxis): KeyGrid<MeshOffsets> {
		val cells = (0 until axes.fold(1) { n, axis -> n * axis.keys.size }).map { cell ->
			var left = cell
			val coordinate = IntArray(axes.size) { a -> (left % axes[a].keys.size).also { left /= axes[a].keys.size } }
			KeyCell(Ints.wrap(coordinate), MeshOffsets(Floats.wrap(offsets(cell))))
		}
		return KeyGrid(axes.toList(), cells)
	}

	/** The weight of key [at] at [value]: 1 on the key, 0 at its neighbours and past them. */
	private fun keyWeight(keys: Floats, at: Int, value: Double): Double {
		val here = keys[at].toDouble()
		return when {
			value < here -> ((value - keys[at - 1]) / (here - keys[at - 1])).coerceAtLeast(0.0)
			value > here -> ((keys[at + 1] - value) / (keys[at + 1] - here)).coerceAtLeast(0.0)
			else -> 1.0
		}
	}

	/** What [grid] adds to coordinate [k]. A cell that is missing or empty adds nothing. */
	private fun exactOffset(grid: KeyGrid<MeshOffsets>, pose: Map<String, Float>, k: Int): Double = grid.cells.sumOf { cell ->
		if (cell.form.deltas.size <= k) return@sumOf 0.0
		grid.axes.indices.fold(cell.form.deltas[k].toDouble()) { offset, a ->
			val axis = grid.axes[a]
			offset * keyWeight(axis.keys, cell.coordinate[a], pose.getValue(axis.parameter).toDouble())
		}
	}

	private fun mesh(id: String, parent: String?, positions: FloatArray, offsets: KeyGrid<MeshOffsets>?, shapes: List<Pair<String, FloatArray>> = emptyList()) = Mesh(
		id, id, parent, geometry = MeshGeometry(Floats.of(positions), Floats.wrap(FloatArray(positions.size)), Ints.values(0, 1, 2)), offsets = offsets,
		shapes = shapes.map { (parameter, target) ->
			BlendBinding(parameter, Floats.values(0f, 1f), 0, listOf(null, MeshShape(Floats.of(target), 500f, 1f, Rgb.White, Rgb.Black)))
		},
	)

	private fun rig(default: Float, meshes: List<Mesh>, glues: List<Glue> = emptyList()) = RigIR(
		canvas = Canvas(5000f, 6000f),
		parameters = listOf(
			Parameter("A", "A", -1f, 1f, default), Parameter("B", "B", 0f, 1f, 0f), Parameter("C", "C", -30f, 30f, 0f),
			Parameter("S", "S", 0f, 1f, 0f, blend = true), Parameter("T", "T", 0f, 1f, 0f, blend = true),
		),
		deformers = listOf(warp), meshes = meshes, glues = glues,
	)

	private fun pose(a: Float, b: Float = 0f, c: Float = 0f, s: Float = 0f, t: Float = 0f) = mapOf("A" to a, "B" to b, "C" to c, "S" to s, "T" to t)

	private fun check(ir: RigIR, mesh: String, pose: Map<String, Float>, tolerance: Double, label: String = "", want: (Int) -> Double) {
		val points = IrDeformationEvaluator.evaluate(ir, pose).worldPositions.getValue(mesh)
		for (k in points.indices) {
			val got = if (k % 2 == 0) points[k] else -points[k]
			val error = abs(got - want(k))
			assertTrue(error <= tolerance, "$label at $pose: coordinate $k is $got, $error px from ${want(k)}")
		}
	}

	@Test
	fun keysThatCancelTheRest() {
		val axes = arrayOf(KeyAxis("A", Floats.values(-1f, 0f, 1f)), KeyAxis("B", Floats.values(0f, 1f)), KeyAxis("C", Floats.values(-30f, 0f, 30f)))
		// One, two and three axes: up to eight cells at a time.
		for (count in 1..3) {
			val grid = grid(*axes.copyOf(count).requireNoNulls())
			val ir = rig(0f, listOf(mesh("M", "W", rest, grid)))
			for (pose in listOf(pose(-0.93f, 0.13f, 4.7f), pose(-0.4f, 0.5f, -21.3f), pose(0.31f, 0.86f, 0f), pose(0.77f, 0f, 12.9f), pose(0f, 1f, -30f))) {
				check(ir, "M", pose, 0.01, "$count axes") { k -> inWarp(k, rest[k] + exactOffset(grid, pose, k)) }
			}
		}
	}

	/** The offsets a shape replaces are as large as its own, also at a default between keys. A glued mesh takes both over. */
	@Test
	fun blendShapesAndGlue() {
		val default = pose(0.37f)
		val grid = grid(KeyAxis("A", Floats.values(-1f, 0f, 1f)))
		val shapes = listOf("S" to offsets(40), "T" to offsets(41))
		val ir = rig(
			default.getValue("A"),
			listOf(mesh("M", "W", rest, grid, shapes), mesh("Glued", null, FloatArray(rest.size) { 100f }, null)),
			listOf(Glue("G", "M", "Glued", List(rest.size / 2) { GluePair(it, it, 0f, 1f) }, intensity = 1f)),
		)
		for (pose in listOf(default, pose(0.37f, s = 1f), pose(0f, s = 0.63f, t = 0.29f), pose(-0.71f, s = 0.41f, t = 0.9f))) {
			for (mesh in listOf("M", "Glued")) check(ir, mesh, pose, 0.01, mesh) { k ->
				inWarp(k, rest[k] + exactOffset(grid, pose, k) + shapes.sumOf { (id, target) -> pose.getValue(id) * (target[k] - exactOffset(grid, default, k)) })
			}
		}
	}

	/** `.p2lrt` leaves out keys that move nothing, and editing can too: the vertices stay at rest there. */
	@Test
	fun missingAndEmptyKeysLeaveTheVerticesAtRest() {
		val moved = FloatArray(rest.size) { 310.25f - 97.5f * it }
		val axis = listOf(KeyAxis("A", Floats.values(-1f, 0f, 1f)))
		fun cell(at: Int, vararg deltas: Float) = KeyCell(Ints.values(at), MeshOffsets(Floats.wrap(deltas)))
		val low = cell(0, *moved)
		val high = cell(2, *FloatArray(rest.size) { -2f * moved[it] })
		val target = FloatArray(rest.size) { 0.5f * moved[rest.size - 1 - it] }
		for ((label, grid) in listOf(
			"missing" to KeyGrid(axis, listOf(low, high)),
			"empty" to KeyGrid(axis, listOf(low, cell(1), high)),
			"never moved" to KeyGrid(axis, listOf(cell(0))),
		)) {
			val ir = rig(0f, listOf(mesh("M", null, rest, grid, listOf("S" to target))))
			val still = IrDeformationEvaluator.evaluate(ir, pose(0f)).worldPositions.getValue("M")
			assertContentEquals(FloatArray(rest.size) { if (it % 2 == 0) rest[it] else -rest[it] }, still, label)
			for (pose in listOf(pose(-1f), pose(-0.99f), pose(-0.25f), pose(0.6f), pose(1f), pose(0f, s = 1f), pose(0.6f, s = 0.3f), pose(-1f, s = 0.7f))) {
				check(ir, "M", pose, 0.002, label) { k -> rest[k] + exactOffset(grid, pose, k) + pose.getValue("S").toDouble() * target[k] }
			}
		}
	}
}
