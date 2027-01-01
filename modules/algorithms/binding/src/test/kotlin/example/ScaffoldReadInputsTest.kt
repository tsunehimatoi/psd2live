/**
 * Verifies [ScaffoldAlgorithm] read-input tracking for reuse on unrelated edits and invalidation on structural changes.
 */
package example

import io.github.psd2live.algorithms.binding.ScaffoldAlgorithm
import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.core.modifier.ModifierReadKey
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.eval.withDerivedRenderRoot
import io.github.psd2live.format.model.*
import kotlin.test.*

class ScaffoldReadInputsTest {
    private val target = drawable("target")
    private val others = listOf(drawable("other-a"), drawable("other-b"))
    private val authored = "authored"
    private val frame = "source-frame"
    private val part = "source-part"
    private val material = RigIR(Canvas(0f, 0f), emptyList(), deformers = listOf(warp(authored, null)),
        meshes = listOf(target) + others, rootChildren = listOf(ChildRef.MeshRef(target.id))).withDerivedRenderRoot()
    private val template = RigIR(Canvas(0f, 0f), emptyList(), parts = listOf(Part(part, "Source", listOf(ChildRef.MeshRef(target.id)))),
        deformers = listOf(warp(frame, part)), meshes = listOf(target.copy(parent = frame)), rootChildren = listOf(ChildRef.PartRef(part)))
    private val context = ScaffoldAlgorithm.capture(template, material, mapOf(target.id to target.id))
    private val instance = RigModifierInstance("structure", "rig.scaffold", 2, listOf(ModifierTarget("mesh", target.id)))

    @Test fun unrelatedMeshGeometryAndAppearanceCanReuseTheObservedChanges() {
        val input = material
        val view = ModifierEvaluationInput(input, context)
        val algorithm = ScaffoldAlgorithm()
        val changes = algorithm.changes(view, instance) {}
        val reads = view.reads()
        assertTrue(ModifierReadKey("meshIds") in reads.keys)
        assertEquals(setOf(ModifierReadKey("mesh", target.id)), reads.keys.filter { it.section == "mesh" }.toSet())
        assertTrue(ModifierReadKey("context") in reads.keys)

        val unrelated = input.meshes[1]
        val changedGeometry = requireNotNull(unrelated.geometry).copy(
            positions = Floats.values(0.1f, 0.1f, 0.8f, 0.2f, 0.3f, 0.9f),
            uvs = Floats.values(0.1f, 0.1f, 0.9f, 0.1f, 0.1f, 0.9f),
        )
        val replacement = unrelated.copy(geometry = changedGeometry, opacity = 0.42f, drawOrder = 37f)
        val updated = input.copy(meshes = listOf(input.meshes[0], replacement, input.meshes[2]))
        assertTrue(reads.matches(updated, context))
        val reused = changes.apply(updated)
        assertSame(replacement, reused.meshes[1])
        assertEquals(algorithm.evaluate(updated, instance, context) {}, reused)
    }

    @Test fun meshMembershipOrderTargetAndAuthoredFrameInvalidate() {
        val reparented = material.copy(meshes = material.meshes.map {
            if (it.id == target.id) it.copy(parent = authored) else it
        })
        val view = ModifierEvaluationInput(reparented, context)
        ScaffoldAlgorithm().changes(view, instance) {}
        val reads = view.reads()
        assertTrue(reads.matches(reparented, context))
        assertFalse(reads.matches(reparented.copy(meshes = reparented.meshes.dropLast(1)), context))
        val added = reparented.meshes.last().copy(id = "added")
        assertFalse(reads.matches(reparented.copy(meshes = reparented.meshes + added), context))
        assertFalse(reads.matches(reparented.copy(meshes = listOf(reparented.meshes[0], reparented.meshes[2], reparented.meshes[1])), context))
        val changedTarget = reparented.meshes.first().copy(parent = null)
        assertFalse(reads.matches(reparented.copy(meshes = listOf(changedTarget) + reparented.meshes.drop(1)), context))
        val authoredFrameChanged = reparented.copy(deformers = listOf(warp(authored, null, 2f)))
        assertFalse(reads.matches(authoredFrameChanged, context))
    }

    private fun drawable(id: String) = Mesh(
        id, id, null,
        geometry = MeshGeometry(Floats.values(0.2f, 0.2f, 0.7f, 0.2f, 0.2f, 0.7f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)),
        offsets = null,
    )

    private fun warp(id: String, part: String?, scale: Float = 1f) = Deformer.Warp(
        id, id, null, part, 1, 1, true,
        KeyGrid.single(LatticePoints(Floats.values(0f, 0f, scale, 0f, 0f, scale, scale, scale))),
    )
}
