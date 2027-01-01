/** Verifies scaffold binding keeps deterministic identities across shared and historical hierarchies. */
package example

import io.github.psd2live.algorithms.binding.ScaffoldAlgorithm
import io.github.psd2live.algorithms.binding.ScaffoldBinding
import io.github.psd2live.core.modifier.ModifierAlgorithmContext
import io.github.psd2live.core.modifier.ModifierAlgorithmResource
import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.compile.RigIrBinary
import io.github.psd2live.format.model.*
import kotlin.test.*

class ScaffoldBindingTest {
    @Test fun sharedAndHistoricalHierarchiesKeepDeterministicIdentities() {
        val warpId = "frame"
        val partId = "body"
        val meshes = listOf("a", "b").map { id ->
            Mesh(id, id, null,
                geometry = MeshGeometry(Floats.values(0f, 0f, 1f, 0f, 0f, 1f), Floats.wrap(FloatArray(6)), Ints.values(0, 1, 2)),
                offsets = null)
        }
        val material = RigIR(Canvas(0f, 0f), emptyList(), meshes = meshes, rootChildren = meshes.map { ChildRef.MeshRef(it.id) })
        val template = material.copy(
            parts = listOf(Part(partId, "body", meshes.map { ChildRef.MeshRef(it.id) })),
            deformers = listOf(Deformer.Warp(warpId, "frame", null, partId, 1, 1, true,
                KeyGrid.single(LatticePoints(Floats.values(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))))),
            meshes = meshes.map { it.copy(parent = warpId) },
            rootChildren = listOf(ChildRef.PartRef(partId)),
        )
        val source = ScaffoldBinding.CapturedSource(meshes.associate { it.id to template }, meshes)
        assertTrue(source.originalMaterial(meshes.first(), template.meshes.first()))
        assertFalse(source.originalMaterial(meshes.first().copy(parent = warpId), template.meshes.first()))
        for (version in 1..2) {
            val instance = RigModifierInstance("structure", "rig.scaffold", version, meshes.map { ModifierTarget("mesh", it.id) })
            val output = ScaffoldBinding.apply(material, instance, source) {}
            assertEquals(if (version == 2) 1 else 2, output.deformers.size)
            assertEquals(if (version == 2) 1 else 2, output.parts.size)
            meshes.forEach { mesh ->
                val expected = ScaffoldBinding.deformerId(instance, mesh.id, warpId)
                assertEquals(expected, output.meshes.single { it.id == mesh.id }.parent)
                assertSame(mesh.geometry, output.meshes.single { it.id == mesh.id }.geometry)
            }
            assertTrue(output.rootChildren.all { it is ChildRef.PartRef })
            assertEquals(meshes.map { it.id }.toSet(), output.parts.flatMap { it.children }.filterIsInstance<ChildRef.MeshRef>().map { it.id }.toSet())
            assertFailsWith<IllegalArgumentException> { ScaffoldBinding.apply(output, instance, source) {} }
            assertFailsWith<InterruptedException> { ScaffoldBinding.apply(material, instance, source) { throw InterruptedException() } }
            assertTrue(material.deformers.isEmpty())
        }
        val rich = material.copy(meshes = material.meshes.map { it.copy(userData = "unused".repeat(500)) })
        val targets = mapOf("a" to "a")
        val slim = ScaffoldAlgorithm.capture(template, rich, targets)
        val full = ModifierAlgorithmContext(slim.values, mapOf(
            "template" to ModifierAlgorithmResource(RigIrBinary.encode(template)),
            "materials" to ModifierAlgorithmResource(RigIrBinary.encode(rich)),
        ))
        assertTrue(slim.resources.values.sumOf { it.size } < full.resources.values.sumOf { it.size })
        assertEquals(listOf("a"), RigIrBinary.decode(slim.resources.getValue("materials").read()).meshes.map { it.id })
        val algorithm = ScaffoldAlgorithm()
        for (version in 1..2) {
            val instance = RigModifierInstance("structure", "rig.scaffold", version, listOf(ModifierTarget("mesh", "a")))
            assertEquals(algorithm.evaluate(material, instance, full) {}, algorithm.evaluate(material, instance, slim) {})
            // Force the authored-coordinate transport path instead of the untouched-material shortcut.
            val authored = material.copy(meshes = material.meshes.map { mesh ->
                mesh.copy(geometry = mesh.geometry!!.let {
                    MeshGeometry(Floats.wrap(it.positions.shared().map { v -> v + .1f }.toFloatArray()), it.uvs, it.indices)
                })
            })
            assertEquals(algorithm.evaluate(authored, instance, full) {}, algorithm.evaluate(authored, instance, slim) {})
        }
    }
}
