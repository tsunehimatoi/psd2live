/** Verifies legacy eye blink motion and EyeLegacyAlgorithm emitted geometry, channels, masks, and gaze lattices. */
package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.format.model.*
import kotlin.test.*

class EyeLegacyAlgorithmTest {
    private val frame = Bounds(0f, 0f, 40f, 30f)
    private val tuning = EyeLegacyMotion.Tuning(34f, 38f, 75f, 5f, 10f, 10f, 20f)

    @Test
    fun pairedLashUsesSeparateEyesAndPreservesSignedOpenZeros() {
        val bounds = Bounds(0f, 0f, 40f, 20f)
        val white = listOf(Bounds(0f, 10f, 20f, 20f), Bounds(20f, 10f, 40f, 20f))
        val eye = ScaffoldMesh.Geometry.Eye(true, bounds, white, 10f, 0, null, 34f, 38f, 75f)
        val grid = EyeLegacyMotion.blink(floatArrayOf(10f, 18f, 30f, 18f), frame, eye, Side.NONE, 20f)
        assertEquals(listOf(EyeLegacyMotion.leftOpen, EyeLegacyMotion.rightOpen), grid.axes.map { it.parameter })
        fun cell(left: Int, right: Int) = grid.cells.single { it.coordinate.shared().contentEquals(intArrayOf(left, right)) }.form.deltas
        val closedY = (10f + 10f * 34f / 100f + 10f * 38f / 100f + (18f - 10f) * .75f - 18f) / 30f
        assertEquals(closedY, cell(1, 0)[1], .000001f)
        assertEquals(closedY, cell(0, 1)[3], .000001f)
        assertEquals(0f, cell(0, 1)[1])
        assertEquals(0f, cell(1, 0)[3])

        val negative = EyeLegacyMotion.blink(floatArrayOf(10f, 28f), frame, eye.copy(centroidY = 25f), Side.RIGHT, 20f)
        assertEquals((-0f).toRawBits(), negative.cells.last().form.deltas[1].toRawBits())
    }

    @Test
    fun versionedSourceEmitsOnlyOwnedGeometryChannelsMasksAndParameterRelations() {
        val points = floatArrayOf(12f, 12f, 16f, 12f, 12f, 18f)
        val raw = ScaffoldMesh.RawMesh(points, floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f), intArrayOf(0, 1, 2))
        val mesh = MeshGeometry(Floats.wrap(points), Floats.wrap(raw.atlasUvs), Ints.wrap(raw.triangles))
        val gazeId = ScaffoldHead.gazeId(Side.RIGHT)
        val gaze = Deformer.Warp(gazeId, "Gaze", null, null, 2, 2, true, EyeLegacyMotion.gaze(tuning.copy(gazeX = 0f, gazeY = 0f)))
        val input = RigIR(Canvas(0f, 0f), emptyList(), deformers = listOf(gaze), meshes = listOf(
            Mesh("iris", "iris", gazeId, ColorBlend.NORMAL, geometry = mesh, offsets = null),
            Mesh("closed", "closed", null, ColorBlend.NORMAL, geometry = mesh, offsets = null),
            Mesh("white", "white", null, ColorBlend.NORMAL, geometry = mesh, offsets = null),
        ))
        val resource = ScaffoldMeshContext.capture(listOf("iris", "closed").map {
            ScaffoldMeshContext.Material(it, it, raw, ScaffoldMesh.Geometry.Zero)
        }).resources.getValue("source_meshes")
        val measurements = EyeLegacyInputs(20f, tuning, mapOf(
            "iris" to EyeLegacyInputs.Layer(Side.RIGHT, frame, iris = ScaffoldMesh.Geometry.Iris(14f, 14f, 5f, 10f), irisSource = EyeOpeningObservation("iris", "iris", Side.RIGHT, frame, 14f, 14f, "", null, null)),
            "closed" to EyeLegacyInputs.Layer(Side.RIGHT, frame, closedDrawing = true),
        ), resource, listOf(EyeOpeningObservation("white", "white", Side.RIGHT, frame, 14f, 14f, "", null, null)))
        val contract = measurements.encode()
        assertEquals(contract.values, EyeLegacyInputs.decode(contract).encode().values)
        val algorithm = EyeLegacyAlgorithm(EyeLegacyInputs.decode(contract))
        val definitions = listOf(EyeLegacyMotion.leftOpen, EyeLegacyMotion.rightOpen).map { Parameter(it, it, 0f, 1f, 1f) } +
            listOf(EyeLegacyMotion.gazeX, EyeLegacyMotion.gazeY, EyeLegacyMotion.irisForm).map { Parameter(it, it, -1f, 1f, 0f) }
        val changes = algorithm.canonicalChanges(input, definitions, "Eyes")
        assertEquals(setOf("mesh", "deformer", "parameter", "hierarchy", "relations"), changes.writeKinds())
        val result = changes.apply(input)
        assertSame(input.meshes.last(), result.meshes.last())
        assertEquals(listOf("white"), result.meshes.first().maskedBy)
        val track = result.meshes[1].channels[Channel.OPACITY]!!
        assertEquals(EyeLegacyMotion.rightOpen, track.axes.single().parameter)
        assertEquals(listOf(ChannelValue.Scalar(1f), ChannelValue.Scalar(0f)), track.cells.map { it.form })
        val lattice = (result.deformers.single() as Deformer.Warp).lattice!!
        assertEquals(.1f, lattice.cells.last().form.points[0], .000001f)
        assertEquals(-.2f, lattice.cells.last().form.points[1], .000001f)
    }
}
