/** Verifies IR deformation evaluation, projection precision, deformer cascades, blend shapes, glue, and rest-space rebasing. */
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
import io.github.psd2live.format.model.Pivot
import io.github.psd2live.format.model.Rgb
import io.github.psd2live.format.model.RigIR
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IrDeformEvalTest {
	@Test
	fun absoluteProjectionPrecisionDoesNotScaleWithCanvasExtent() {
		for (extent in listOf(100f, 10_000f, 100_000f)) {
			val mapping = IrMeshSpaceMapping(
				IrWarpWorld(floatArrayOf(0f, 0f, extent, 0f, 0f, extent, extent, extent), 1, 1, true, 0f),
			)
			val seed = floatArrayOf(0.5f, 0.5f, 0.25f, 0.25f)
			val rest = mapping.localToWorld(seed)
			val target = rest.copyOf().also { it[0] += 0.25f; it[1] -= 0.25f }
			val local = mapping.worldToLocalLinearized(target, seed, rest, setOf(0), worldTolerance = 0.01f)
			val reached = mapping.localToWorld(local)
			assertTrue(abs(reached[0] - target[0]) <= 0.02f)
			assertTrue(abs(reached[1] - target[1]) <= 0.02f)
			assertContentEquals(seed.copyOfRange(2, 4), local.copyOfRange(2, 4))
			if (extent == 100_000f) {
				val coarse = mapping.localToWorld(mapping.worldToLocalLinearized(target, seed, rest, setOf(0)))
				assertTrue(abs(coarse[0] - target[0]) > 0.05f)
			}
		}
	}

	@Test
	fun unreachableDegenerateCagesKeepSeedsAndRejectInvalidTolerances() {
		val mapping = IrMeshSpaceMapping(IrWarpWorld(FloatArray(8), 1, 1, true, 0f))
		val seed = floatArrayOf(0.5f, 0.5f)
		val target = floatArrayOf(10f, 10f)
		assertContentEquals(seed, mapping.worldToLocalLinearized(target, seed, FloatArray(2), setOf(0), worldTolerance = 0.01f))
		for (invalid in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
			assertFailsWith<IllegalArgumentException> {
				mapping.worldToLocalLinearized(target, seed, FloatArray(2), setOf(0), worldTolerance = invalid)
			}
		}
	}

	@Test
	fun evaluatorMatchesDeformerCascadeBlendShapesAndGlue() {
		val warp = Deformer.Warp(
			id = "w",
			name = "w",
			parent = "r",
			part = null,
			rows = 1,
			columns = 1,
			bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(0f, 0f, 100f, 0f, 0f, 100f, 100f, 100f))),
			opacity = 0.5f,
		)
		val rot = Deformer.Rotation(
			id = "r",
			name = "r",
			parent = null,
			part = null,
			baseAngle = 0f,
			pivot = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), Pivot(10f, 20f, 0f, 1f)),
					KeyCell(Ints.values(1), Pivot(10f, 20f, 90f, 2f)),
				),
			),
			opacity = 0.8f,
		)
		val mesh = Mesh(
			id = "m",
			name = "m",
			parent = "w",
			geometry = MeshGeometry(Floats.values(0.5f, 0.5f, 0f, 0f), Floats.values(0f, 0f, 1f, 1f), Ints.values(0, 1, 0)),
			offsets = null,
			shapes = listOf(
				BlendBinding(
					parameter = "B",
					keys = Floats.values(0f, 1f),
					neutralIndex = 0,
					shapes = listOf(
						null,
						MeshShape(Floats.values(0.1f, 0f, 0f, 0f), 500f, 1f, Rgb.White, Rgb.Black),
					),
				),
			),
		)
		val anchor = Mesh(
			id = "a",
			name = "a",
			parent = null,
			geometry = MeshGeometry(Floats.values(10f, 20f), Floats.values(0f, 0f), Ints.Empty),
			offsets = null,
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(
				Parameter("P", "P", 0f, 1f, 0f),
				Parameter("B", "B", 0f, 1f, 0f, blend = true),
			),
			deformers = listOf(rot, warp),
			meshes = listOf(mesh, anchor),
			glues = listOf(Glue("g", "m", "a", listOf(GluePair(1, 0, 1f, 0f)), intensity = 1f)),
		)
		val geom = IrDeformationEvaluator.evaluate(ir, mapOf("P" to 0f, "B" to 0.5f))
		// Opacity cascades: 0.8 * 0.5 = 0.4
		assertEquals(0.4f, geom.opacity.getValue("m"), 1e-5f)
		// Vertex 0: local (0.5 + 0.05, 0.5) = (0.55, 0.5) -> warp (55, 50) -> rot (+10, +20) = (65, 70), Y-negated -> -70
		assertEquals(65f, geom.worldPositions.getValue("m")[0], 1e-3f)
		assertEquals(-70f, geom.worldPositions.getValue("m")[1], 1e-3f)
		// Vertex 1 glued to anchor (10, -20)
		assertEquals(10f, geom.worldPositions.getValue("m")[2], 1e-3f)
		assertEquals(-20f, geom.worldPositions.getValue("m")[3], 1e-3f)

		// GeometryEvaluator session matches with canvas Y-down
		IrDeformationEvaluator.open(ir).use { session ->
			val posed = session.evaluate(mapOf("P" to 0f, "B" to 0.5f))
			assertEquals(65f, posed.positions.getValue("m")[0], 1e-3f)
			assertEquals(70f, posed.positions.getValue("m")[1], 1e-3f)
		}
	}

	@Test
	fun restMeshesToCanvasSpaceAndCanvasToParentSpaceForRoundTripIncludingClampedHiddenMesh() {
		val warp = Deformer.Warp(
			id = "w",
			name = "w",
			parent = null,
			part = null,
			rows = 1,
			columns = 1,
			bilinear = true,
			lattice = KeyGrid.single(LatticePoints(Floats.values(10f, 20f, 110f, 20f, 10f, 120f, 110f, 120f))),
		)
		val visibleMesh = Mesh(
			id = "vis",
			name = "vis",
			parent = "w",
			geometry = MeshGeometry(Floats.values(0.5f, 0.5f), Floats.values(0f, 0f), Ints.Empty),
			offsets = KeyGrid(
				listOf(KeyAxis("P", Floats.values(0f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(0.2f, 0f))),
				),
			),
		)
		// Hidden at default P=0 because its axis starts at 0.5
		val toggleMesh = Mesh(
			id = "tog",
			name = "tog",
			parent = "w",
			geometry = MeshGeometry(Floats.values(0.25f, 0.25f), Floats.values(0f, 0f), Ints.Empty),
			offsets = KeyGrid(
				listOf(KeyAxis("T", Floats.values(0.5f, 1f))),
				listOf(
					KeyCell(Ints.values(0), MeshOffsets(Floats.values(0f, 0f))),
					KeyCell(Ints.values(1), MeshOffsets(Floats.values(0.1f, 0f))),
				),
			),
		)
		val ir = RigIR(
			canvas = Canvas(200f, 200f),
			parameters = listOf(Parameter("P", "P", 0f, 1f, 0f), Parameter("T", "T", 0f, 1f, 0f)),
			deformers = listOf(warp),
			meshes = listOf(visibleMesh, toggleMesh),
		)

		val canvasIr = restMeshesToCanvasSpace(ir)
		val visCanvas = canvasIr.meshes.first { it.id == "vis" }.geometry!!.positions.shared()
		val togCanvas = canvasIr.meshes.first { it.id == "tog" }.geometry!!.positions.shared()
		assertContentEquals(floatArrayOf(60f, 70f), visCanvas, 1e-3f)
		assertContentEquals(floatArrayOf(35f, 45f), togCanvas, 1e-3f)

		// Evaluation at P=1 stays identical after rebasing
		val origAt1 = IrDeformationEvaluator.evaluate(ir, mapOf("P" to 1f)).worldPositions.getValue("vis")
		val rebasedAt1 = IrDeformationEvaluator.evaluate(canvasIr, mapOf("P" to 1f)).worldPositions.getValue("vis")
		assertContentEquals(origAt1, rebasedAt1, 1e-3f)

		// Inverse seam maps canvas rest back to parent UV
		val seam = canvasToParentSpaceFor(canvasIr)
		val visBack = assertNotNull(seam("vis", visCanvas))
		val togBack = assertNotNull(seam("tog", togCanvas))
		assertContentEquals(floatArrayOf(0.5f, 0.5f), visBack, 1e-4f)
		assertContentEquals(floatArrayOf(0.25f, 0.25f), togBack, 1e-4f)
		assertNull(seam("missing", floatArrayOf(0f, 0f)))
	}

	/** Meshes that take turns have no pose in common that shows them, and their warp stands elsewhere at each of theirs. */
	@Test
	fun meshesHiddenInTurnGoToTheCanvasAndBackEachAtItsOwnPose() {
		fun square(left: Float) = LatticePoints(Floats.values(left, 0f, left + 100f, 0f, left, 100f, left + 100f, 100f))
		val warp = Deformer.Warp(
			"w", "w", parent = null, part = null, rows = 1, columns = 1, bilinear = true,
			lattice = KeyGrid(listOf(KeyAxis("T", Floats.values(0f, 3f))), listOf(KeyCell(Ints.values(0), square(0f)), KeyCell(Ints.values(1), square(300f)))),
		)
		fun mesh(id: String, from: Float, to: Float) = Mesh(
			id, id, "w", geometry = MeshGeometry(Floats.values(0.5f, 0.25f), Floats.values(0f, 0f), Ints.Empty),
			offsets = KeyGrid(listOf(KeyAxis("T", Floats.values(from, to))), List(2) { KeyCell(Ints.values(it), MeshOffsets(Floats.values(0f, 0f))) }),
		)
		val ir = RigIR(
			canvas = Canvas(400f, 100f), parameters = listOf(Parameter("T", "T", 0f, 3f, 0f)), deformers = listOf(warp),
			meshes = listOf(mesh("first", 1f, 1.5f), mesh("second", 2f, 2.5f)),
		)
		val canvasIr = restMeshesToCanvasSpace(ir)
		val back = canvasToParentSpaceFor(canvasIr)
		for ((id, x) in listOf("first" to 150f, "second" to 250f)) {
			val onCanvas = canvasIr.meshes.single { it.id == id }.geometry!!.positions.shared()
			assertContentEquals(floatArrayOf(x, 25f), onCanvas, 1e-3f)
			assertContentEquals(floatArrayOf(0.5f, 0.25f), assertNotNull(back(id, onCanvas)), 1e-4f)
		}
	}

	/** A mesh rests in the space of its parent, or on the canvas already if an older .cmo3 import has saved its project. */
	@Test
	fun meshesAtRestAreFoundInTheSpaceOfTheirParentAndOnTheCanvas() {
		val deformers = listOf(
			Deformer.Warp("warp", "warp", null, null, rows = 1, columns = 1, bilinear = true, lattice = KeyGrid.single(
				LatticePoints(Floats.values(1000f, 2000f, 4000f, 2000f, 1000f, 3000f, 4000f, 3000f)),
			)),
			Deformer.Rotation("rotation", "rotation", null, null, baseAngle = 0f, pivot = KeyGrid.single(Pivot(700f, 900f, 0f, 1f))),
		)
		fun box(left: Float, top: Float, right: Float, bottom: Float) = floatArrayOf(left, top, right, top, right, bottom, left, bottom)
		val inWarp = box(0.5f, 0.5f, 0.6f, 0.7f)
		val warped = box(2500f, 2500f, 2800f, 2700f)
		val inRotation = box(-50f, -20f, 50f, 20f)
		val turned = box(650f, 880f, 750f, 920f)
		class Case(val id: String, val parent: String, val rest: FloatArray, val onCanvas: FloatArray, vararg val keys: FloatArray)
		val cases = listOf(
			Case("in the warp", "warp", inWarp, warped, box(0.5f, 0.6f, 0.6f, 0.6f), inWarp),
			Case("in the warp, no keys", "warp", inWarp, warped),
			Case("in the warp, all keys by the corner of the canvas", "warp", inWarp, warped, box(-0.33f, -2f, -0.23f, -1.8f)),
			Case("in the rotation, one key by the corner of the canvas", "rotation", inRotation, turned, box(-750f, -920f, -650f, -880f), inRotation),
			Case("on the canvas under the warp", "warp", warped, warped, inWarp),
			Case("on the canvas under the warp, closed", "warp", warped, warped, box(0.5f, 0.6f, 0.6f, 0.6f)),
			Case("on the canvas under the rotation", "rotation", turned, turned, inRotation, box(-40f, -20f, 60f, 20f)),
		)
		val ir = RigIR(
			canvas = Canvas(5000f, 4000f), parameters = listOf(Parameter("P", "P", 0f, 1f, 0f)), deformers = deformers,
			meshes = cases.map { case ->
				val axes = if (case.keys.size < 2) emptyList() else listOf(KeyAxis("P", Floats.values(0f, 1f)))
				Mesh(case.id, case.id, case.parent, geometry = MeshGeometry(Floats.wrap(case.rest), Floats.wrap(FloatArray(8)), Ints.values(0, 1, 2, 0, 2, 3)),
					offsets = if (case.keys.isEmpty()) null else KeyGrid(axes, case.keys.mapIndexed { i, key ->
						KeyCell(if (axes.isEmpty()) Ints.Empty else Ints.values(i), MeshOffsets(Floats.wrap(FloatArray(8) { key[it] - case.rest[it] })))
					}))
			},
		)
		val atRest = meshesAtRestOnCanvas(ir)
		for (case in cases) {
			val found = atRest.getValue(case.id)
			assertTrue(found.indices.all { abs(found[it] - case.onCanvas[it]) <= 1e-2f }, "${case.id}: ${found.toList()}")
		}
	}

	private fun assertContentEquals(expected: FloatArray, actual: FloatArray, tol: Float) {
		assertEquals(expected.size, actual.size)
		for (i in expected.indices) {
			assertTrue(abs(expected[i] - actual[i]) <= tol, "index $i: expected ${expected[i]}, got ${actual[i]}")
		}
	}
}
