/** Verifies scaffold source organization matches legacy templates for historical and shared identifiers. */
package example

import io.github.psd2live.algorithms.binding.ScaffoldAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldParts
import io.github.psd2live.algorithms.binding.ScaffoldPartsContext
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

class ScaffoldAlgorithmOrganizationTest {
    @Test fun capturedSourceOrganizationMatchesTheLegacyTemplateForHistoricalAndSharedIds() {
        val first = drawable("source-face")
        val second = drawable("untargeted-face")
        val other = drawable("untargeted-body")
        val copied = first.copy(id = "copied-face")
        val sourceDrawables = listOf(first, second, other)
        val materialDrawables = listOf(second, copied, other)
        val classifications = listOf(
            ScaffoldParts.Material(first.id, ScaffoldParts.Slot.FACE, 3),
            ScaffoldParts.Material(second.id, ScaffoldParts.Slot.FACE, 1),
            ScaffoldParts.Material(other.id, ScaffoldParts.Slot.BODY, 0),
        )
        val label = { key: String -> "part ${key.substringAfterLast('.')}" }
        val tree = ScaffoldParts.build(classifications, label)
        val frame = "source-warp"
        val lattice = LatticePoints(Floats.values(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
        val template = RigIR(Canvas(0f, 0f), emptyList(), parts = tree.parts, deformers = listOf(
            Deformer.Warp(frame, "source warp", null, ScaffoldParts.Slot.FACE.id, 1, 1, true, KeyGrid.single(lattice)),
        ), meshes = sourceDrawables.map { it.copy(parent = frame) }, rootChildren = tree.rootChildren)
        val material = RigIR(Canvas(0f, 0f), emptyList(), meshes = materialDrawables,
            rootChildren = materialDrawables.map { ChildRef.MeshRef(it.id) })
        val targets = mapOf(copied.id to first.id)
        val legacy = ScaffoldAlgorithm.capture(template, material, targets)
        val direct = ScaffoldAlgorithm.capture(template, material, targets,
            organization = ScaffoldPartsContext.capture(classifications, label))
        assertEquals("scaffold/1", legacy.values.getValue("schema").jsonPrimitive.content)
        assertEquals("scaffold/2", direct.values.getValue("schema").jsonPrimitive.content)
        val oldFrames = RigIrBinary.decode(legacy.resources.getValue("template").read())
        assertTrue(oldFrames.parts.isNotEmpty())
        assertTrue(oldFrames.rootChildren.isNotEmpty())
        val newFrames = RigIrBinary.decode(direct.resources.getValue("template").read())
        assertTrue(newFrames.parts.isEmpty())
        assertTrue(newFrames.rootChildren.isEmpty())
        assertNull(newFrames.rootPart)

        val algorithm = ScaffoldAlgorithm()
        for (version in 1..2) {
            val aliases = if (version == 1) emptyMap() else mapOf(
                "shared/deformer:$frame" to "kept-warp",
                "shared/part:PartHead" to "kept-head",
                "shared/part:PartFace" to "kept-face",
            )
            val instance = RigModifierInstance("structure", "rig.scaffold", version,
                listOf(ModifierTarget("mesh", copied.id)), outputAliases = aliases)
            val expected = algorithm.evaluate(material, instance, legacy) {}
            val result = algorithm.evaluate(material, instance, direct) {}
            assertEquals(expected, result)
            assertNull(result.meshes.single { it.id == second.id }.parent)
            assertNull(result.meshes.single { it.id == other.id }.parent)
            if (version == 2) {
                assertEquals("kept-warp", result.meshes.single { it.id == copied.id }.parent)
                val face = result.parts.single { it.id == "kept-face" }
                assertEquals(listOf(ChildRef.MeshRef(copied.id)), face.children)
                assertTrue(ChildRef.PartRef(face.id) in result.parts.single { it.id == "kept-head" }.children)
            }
        }
    }

    private fun drawable(id: String) = Mesh(id, id, null,
        geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)),
        offsets = null)
}
