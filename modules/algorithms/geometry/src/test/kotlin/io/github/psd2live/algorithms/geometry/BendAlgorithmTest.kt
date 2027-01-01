/**
 * Verifies [BendAlgorithm] bends only the rest positions of the selected mesh and rejects invalid targets or angles.
 */
package io.github.psd2live.algorithms.geometry

import io.github.psd2live.core.modifier.ModifierTarget
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class BendAlgorithmTest {
    private val geometry = MeshGeometry(
        Floats.values(0f, 0f, 2f, 0f, 1f, 4f), Floats.values(0f, 0f, 1f, 0f, .5f, 1f), Ints.values(0, 1, 2),
    )
    private val deltas = Floats.values(0f, 0f, 0f, 0f, .25f, 0f)
    private val shape = MeshShape(deltas, 0f, 1f, Rgb.White, Rgb.Black)
    private val mesh = Mesh("mesh", "Mesh", null, geometry = geometry, offsets = KeyGrid.single(MeshOffsets(deltas)),
        shapes = listOf(BlendBinding("Blend", Floats.values(0f, 1f), 0, listOf(null, shape))))
    private val input = RigIR(Canvas(8f, 8f), listOf(Parameter("Blend", "Blend", 0f, 1f, 0f, blend = true)),
        meshes = listOf(mesh, mesh.copy(id = "other")))

    @Test fun bendsOnlyTheRestPositionsOfTheSelectedMesh() {
        val result = BendAlgorithm().evaluate(input, instance(90)) {}
        val bent = result.meshes.first()
        val bentGeometry = assertNotNull(bent.geometry)
        val positions = bentGeometry.positions
        val radius = (8.0 / Math.PI).toFloat()
        assertEquals(0f, positions[0])
        assertEquals(0f, positions[1])
        assertEquals(2f, positions[2])
        assertEquals(0f, positions[3])
        assertEquals(1f + radius, positions[4], .00001f)
        assertEquals(radius, positions[5], .00001f)
        assertEquals(mesh, bent.copy(geometry = bentGeometry.copy(positions = geometry.positions)))
        assertEquals(Floats.values(0f, 0f, 2f, 0f, 1f, 4f), input.meshes.first().geometry?.positions)
        assertSame(input.meshes.last(), result.meshes.last())
        assertEquals(input, BendAlgorithm().evaluate(input, instance(0)) {})
    }

    @Test fun invalidTargetsOrAnglesProduceNoCandidate() {
        val bend = BendAlgorithm()
        assertFailsWith<IllegalArgumentException> { bend.evaluate(input, instance(91)) {} }
        assertFailsWith<IllegalArgumentException> { bend.evaluate(input, instance(15, "missing")) {} }
        val tooWide = input.copy(meshes = listOf(mesh.copy(geometry = geometry.copy(
            positions = Floats.values(0f, 0f, 20f, 0f, 10f, 4f)))))
        assertFailsWith<IllegalArgumentException> { bend.evaluate(tooWide, instance(90)) {} }
    }

    private fun instance(angle: Int, target: String = "mesh") = RigModifierInstance("bend", "geometry.bend", 1,
        listOf(ModifierTarget("mesh", target)), config = buildJsonObject { put("angleDegrees", angle) })
}
