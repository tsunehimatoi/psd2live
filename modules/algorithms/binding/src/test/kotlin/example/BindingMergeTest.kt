/**
 * Verifies that BindingMerge merges captured channel edits without application services,
 * preserves input immutability, and honors cancellation checkpoints.
 */
package example

import io.github.psd2live.algorithms.binding.*
import io.github.psd2live.core.modifier.*
import io.github.psd2live.format.eval.VertexSource
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import java.util.concurrent.CancellationException
import kotlin.test.*

class BindingMergeTest {
    @Test fun mergesCapturedChannelsWithoutApplicationServicesAndHonorsCancellation() {
        val mesh = Mesh("mesh", "Mesh", null, ColorBlend.NORMAL, AlphaBlend.OVER, emptyList(), false,
            MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)), null)
        val before = RigIR(Canvas(0f, 0f), emptyList(), meshes = listOf(mesh), rootChildren = listOf(ChildRef.MeshRef(mesh.id)))
        val channels: Channels = mapOf(Channel.OPACITY to KeyGrid.single(ChannelValue.Scalar(.5f)))
        val desired = before.copy(meshes = listOf(mesh.copy(channels = channels)))
        val instance = RigModifierInstance("change", "example", 1, listOf(ModifierTarget("mesh", "mesh")))
        val inputs = object : BindingMerge.Source {
            override fun provider(instance: RigModifierInstance) = instance.copy(type = "rig.scaffold")
            override fun transition(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) = before to desired
            override fun resolveParameter(instance: RigModifierInstance, before: Parameter, declared: Parameter): Parameter? = null
            override fun static(model: RigIR) = model
            override fun onlyMasksChange(before: RigIR, after: RigIR, target: ModifierTarget, branch: Set<String>) =
                BindingComparison().onlyMasksChange(before, after, target.id, branch)
            override fun deformerIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) = emptyMap<String, String>()
            override fun partIds(instance: RigModifierInstance, target: ModifierTarget, checkpoint: () -> Unit) = emptyMap<String, String>()
            override fun requiredParts(model: RigIR, target: ModifierTarget) = emptySet<String>()
            override fun partId(instance: RigModifierInstance, mesh: String, canonical: String, shared: Boolean): String = error("No generated part")
            override fun vertexSources(from: RigIR, original: Mesh, to: RigIR, target: Mesh, checkpoint: () -> Unit): List<VertexSource> =
                error("Native geometry needs no vertex projection")
        }
        val result = BindingMerge.apply(before, instance, inputs) {}
        assertEquals(desired.withDerivedRenderRoot(), result)
        assertTrue(before.meshes.single().channels.isEmpty())
        assertFailsWith<CancellationException> {
            BindingMerge.apply(before, instance, inputs) { throw CancellationException() }
        }
    }
}
