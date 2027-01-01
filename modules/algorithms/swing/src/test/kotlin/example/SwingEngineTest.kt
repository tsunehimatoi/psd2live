/**
 * Verifies standalone SwingGenerator application preserves the rest pose,
 * pinned fulcrum edge, and immutability of the input RigIR.
 */
package example

import io.github.psd2live.algorithms.swing.*
import io.github.psd2live.format.model.*
import kotlin.test.*

class SwingEngineTest {
    @Test fun standaloneGenerationKeepsRestAndPinnedEdge() {
        val points = floatArrayOf(0f, 0f, 10f, 0f, 0f, 30f, 10f, 30f)
        val warp = Deformer.Warp("warp", "Warp", null, null, 1, 1, true,
            KeyGrid.single(LatticePoints(Floats.of(points))))
        val input = RigIR(Canvas(100f, 100f), emptyList(), deformers = listOf(warp))
        val edit = RigSwingEdit.single("swing", "Swing", SwingKind.LATERAL, listOf("warp"), listOf("angle"),
            fulcrum = SwingFulcrum.TOP)
        assertEquals(edit, RigSwingEdit.fromJson(edit.toJson()))
        val (result, issues) = SwingGenerator.applyOne(input, edit)
        assertTrue(issues.isEmpty())
        val grid = (result.deformers.single() as Deformer.Warp).lattice!!
        assertEquals(3, grid.cells.size)
        assertContentEquals(points, grid.cells.single { it.coordinate.shared().contentEquals(intArrayOf(1)) }.form.points.shared())
        grid.cells.forEach { cell ->
            assertContentEquals(points.copyOfRange(0, 4), cell.form.points.shared().copyOfRange(0, 4))
        }
        assertTrue(grid.cells.any { !it.form.points.shared().contentEquals(points) })
        assertTrue(input.parameters.isEmpty())
        assertEquals(1, warp.lattice!!.cells.size)
    }
}
