/**
 * Verifies that BindingProjection retains interpolated geometry when removing axes,
 * preserves source poses without mutating inputs, and rejects invalid poses or cancellation.
 */
package example

import io.github.psd2live.algorithms.binding.BindingProjection
import io.github.psd2live.format.model.*
import kotlin.test.*

class BindingProjectionTest {
    @Test fun removedAxesRetainInterpolatedGeometryAndCapturedSourcePose() {
        val x = "x"; val y = "y"
        val grid = KeyGrid(listOf(KeyAxis(x, Floats.values(0f, 1f)), KeyAxis(y, Floats.values(0f, 1f))),
            (0..1).flatMap { a -> (0..1).map { b ->
                KeyCell(Ints.values(a, b), MeshOffsets(Floats.values(2f + a * 4f + b * 10f, 0f)))
            } })
        val drawable = Mesh("mesh", "mesh", null, geometry = null, offsets = grid)
        val warp = Deformer.Warp("warp", "warp", null, null, 1, 1, true,
            KeyGrid(listOf(KeyAxis(x, Floats.values(0f, 1f))), (0..1).map { key ->
                KeyCell(Ints.values(key), LatticePoints(Floats.wrap(FloatArray(8) { key * 8f })))
            }))
        val input = RigIR(Canvas(0f, 0f), listOf(Parameter(x, "x", 0f, 1f, .25f), Parameter(y, "y", 0f, 1f, 0f)),
            deformers = listOf(warp), meshes = listOf(drawable), rootChildren = listOf(ChildRef.MeshRef(drawable.id)))
        val partial = BindingProjection.retain(input, setOf(y))
        assertEquals(listOf(y), partial.parameters.map { it.id })
        val retained = requireNotNull(partial.meshes.single().offsets)
        assertEquals(listOf(y), retained.axes.map { it.parameter })
        assertEquals(listOf(3f, 13f), retained.cells.sortedBy { it.coordinate[0] }.map { it.form.deltas[0] })
        val lattice = requireNotNull((partial.deformers.single() as Deformer.Warp).lattice)
        assertTrue(lattice.axes.isEmpty())
        assertContentEquals(FloatArray(8) { 2f }, lattice.cells.single().form.points.shared())
        val source = BindingProjection.retain(input, emptySet(), mapOf(x to 1f))
        assertEquals(6f, source.meshes.single().offsets!!.cells.single().form.deltas[0])
        assertTrue(source.meshes.single().offsets!!.axes.isEmpty())
        assertEquals(.25f, input.parameters.first().default)
        assertSame(grid, input.meshes.single().offsets)
        assertFailsWith<InterruptedException> { BindingProjection.retain(input, emptySet(), checkpoint = { throw InterruptedException() }) }
        assertFailsWith<IllegalArgumentException> { BindingProjection.retain(input, emptySet(), mapOf(x to Float.NaN)) }
    }
}
