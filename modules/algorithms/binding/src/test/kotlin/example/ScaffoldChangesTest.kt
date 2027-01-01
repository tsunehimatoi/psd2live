/** Verifies direct scaffold changes match full binding, preserve untouched objects, and honor cancellation. */
package example

import io.github.psd2live.algorithms.binding.ScaffoldBinding
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlin.test.*

class ScaffoldChangesTest {
    private val owner = "authored-part"
    private val sourcePart = "source-part"
    private val frame = "source-frame"
    private val upstream = "authored-frame"
    private val target = drawable("target", 600f)
    private val other = drawable("other", 200f)
    private val untouched = drawable("untouched", 300f)
    private val ordinary = RigIR(
        canvas = Canvas(0f, 0f),
        parameters = emptyList(),
        parts = listOf(
            Part(owner, "Authored group", listOf(ChildRef.MeshRef(target.id), ChildRef.MeshRef(other.id)),
                groupMode = GroupMode.GROUPED, drawOrder = 160),
        ),
        deformers = listOf(warp(upstream, owner)),
        meshes = listOf(other, target, untouched),
        rootChildren = listOf(ChildRef.PartRef(owner), ChildRef.MeshRef(untouched.id)),
    ).withDerivedRenderRoot()
    private val template = RigIR(
        Canvas(0f, 0f), emptyList(),
        parts = listOf(Part(sourcePart, "Source group", listOf(ChildRef.MeshRef(target.id)))),
        deformers = listOf(warp(frame, sourcePart)),
        meshes = listOf(target.copy(parent = frame)),
        rootChildren = listOf(ChildRef.PartRef(sourcePart)),
    )
    private val source = ScaffoldBinding.CapturedSource(mapOf(target.id to template), listOf(target))

    @Test fun directChangesMatchFullBindingAndPreserveUntouchedObjects() {
        for (version in 1..2) for (authored in listOf(false, true)) {
            val instance = instance(version)
            val input = if (authored) ordinary.copy(meshes = ordinary.meshes.map {
                if (it.id == target.id) it.copy(parent = upstream) else it
            }) else ordinary
            val expected = ScaffoldBinding.apply(input, instance, source) {}
            val changes = ScaffoldBinding.applyChanges(input, instance, source) {}
            val actual = changes.apply(input)
            assertEquals(expected, actual)
            assertEquals(setOf("part", "deformer", "mesh", "hierarchy"), changes.writeKinds())
            assertEquals(listOf(target.id), changes.meshes.updated.map { it.before.id })
            assertEquals(listOf(owner), changes.parts.updated.map { it.before.id })
            assertEquals(listOf("other"), changes.parts.updated.single().after.children.map {
                (it as ChildRef.MeshRef).id
            })
            assertEquals(1, changes.deformers.added.size)
            assertEquals(1, changes.parts.added.size)
            assertSame(input.meshes[0], actual.meshes[0])
            assertSame(input.meshes[2], actual.meshes[2])
            assertSame(input.deformers.single(), actual.deformers.first())
            assertFailsWith<IllegalArgumentException> {
                changes.apply(input.copy(meshes = input.meshes.map { if (it.id == target.id) it.copy(opacity = 0.5f) else it }))
            }
        }
    }

    @Test fun directChangesKeepTheInputParameterOrderAndCanBeCanceled() {
        val a = Parameter("a", "A", 0f, 1f, 0f)
        val b = Parameter("b", "B", 0f, 1f, 0f)
        val input = ordinary.copy(
            parameters = listOf(a, b),
            parameterTree = listOf(ParameterNode.Param(b.id), ParameterNode.Param(a.id)),
        )
        val changes = ScaffoldBinding.applyChanges(input, instance(2), source) {}
        val result = changes.apply(input)
        assertTrue(changes.parameters.isEmpty)
        assertNull(changes.parameterTree)
        assertSame(input.parameters, result.parameters)
        assertSame(input.parameterTree, result.parameterTree)

        var checks = 0
        assertFailsWith<InterruptedException> {
            ScaffoldBinding.applyChanges(input, instance(2), source) { if (++checks == 6) throw InterruptedException() }
        }
        assertEquals(listOf(target.id, other.id), ordinary.parts.single().children.map { (it as ChildRef.MeshRef).id })
    }

    private fun instance(version: Int) = RigModifierInstance("scaffold", "rig.scaffold", version, listOf(ModifierTarget("mesh", target.id)),
        outputAliases = if (version == 2) mapOf("shared/deformer:$frame" to "kept-warp", "shared/part:$sourcePart" to "kept-part")
        else emptyMap())

    private fun warp(id: String, part: String) = Deformer.Warp(
        id, id, null, part, 1, 1, true,
        KeyGrid.single(LatticePoints(Floats.values(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))),
    )

    private fun drawable(id: String, drawOrder: Float) = Mesh(
        id, id, null,
        geometry = MeshGeometry(Floats.values(0.2f, 0.2f, 0.7f, 0.2f, 0.2f, 0.7f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)),
        offsets = null, drawOrder = drawOrder,
    )
}
