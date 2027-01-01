/**
 * Verifies that BindingComparison accepts only clipping-mask changes while detecting
 * modifications to opacity, geometry array contents, channels, and ancestor deformers.
 */
package example

import io.github.psd2live.algorithms.binding.BindingComparison
import io.github.psd2live.format.model.*
import kotlin.test.*

class BindingComparisonTest {
    @Test fun acceptsOnlyClippingChangesAndComparesArrayContentsAndAncestorChannels() {
        val parent = Deformer.Warp("parent", "Parent", null, null, 1, 1, true, null)
        val geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2))
        val mesh = Mesh("mesh", "Mesh", parent.id, ColorBlend.NORMAL, AlphaBlend.OVER, emptyList(), false, geometry, null)
        val before = RigIR(Canvas(0f, 0f), emptyList(), deformers = listOf(parent), meshes = listOf(mesh))
        val clipped = mesh.copy(maskedBy = listOf("mask"), invertMask = true,
            geometry = MeshGeometry(Floats.of(geometry.positions.shared()), Floats.of(geometry.uvs.shared()), Ints.of(geometry.indices.shared())))
        val after = before.copy(meshes = listOf(clipped))
        val comparison = BindingComparison()
        fun check(model: RigIR) = comparison.onlyMasksChange(before, model, mesh.id, setOf(parent.id))
        assertTrue(check(after))
        assertFalse(check(after.copy(meshes = listOf(clipped.copy(opacity = .5f)))))
        assertFalse(check(after.copy(meshes = listOf(clipped.copy(geometry = MeshGeometry(
            Floats.wrap(geometry.positions.toArray().also { it[0] = .1f }), geometry.uvs, geometry.indices))))))
        val channels: Channels = mapOf(Channel.OPACITY to KeyGrid.single(ChannelValue.Scalar(.7f)))
        assertFalse(check(after.copy(meshes = listOf(clipped.copy(channels = channels)))))
        assertFalse(check(after.copy(deformers = listOf(parent.copy(channels = channels)))))
        assertFalse(check(after.copy(deformers = emptyList())))
        assertTrue(check(after))
    }
}
