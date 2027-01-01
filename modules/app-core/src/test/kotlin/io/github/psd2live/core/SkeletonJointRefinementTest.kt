/**
 * Verifies skeleton joint sampling rejection and repeated point-insertion refinement against reference ops.
 */
package io.github.psd2live.core

import io.github.psd2live.document.*
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class SkeletonJointRefinementTest {
    @Test fun rigidSamplesRejectSubdivisionsWithoutChangingTheAcceptedGrid() {
        val ranges = mapOf("arm" to (-75f to 95f))
        val sampling = SkeletonSampling(tolerancePx = .75f)
        fun points(angle: Float) = floatArrayOf(angle, angle * angle / 20f, angle, angle * angle / 14f)
        var referenceCalls = 0
        val expected = SkeletonRig.fittedSides(ranges, sampling, {}) { _, angle ->
            referenceCalls++
            points(angle)
        }
        var calls = 0
        val result = SkeletonRig.fittedSides(ranges, sampling, {}, rigidWitness = { _, angle ->
            points(angle).copyOf(2)
        }) { _, angle ->
            calls++
            points(angle)
        }
        assertEquals(expected, result)
        kotlin.test.assertTrue(calls < referenceCalls)
    }

    @Test fun repeatedCutsKeepReferenceTopologyAndOriginalVertexWeights() {
        val rest = floatArrayOf(0f, 0f, 80f, 0f, 80f, 60f, 0f, 60f)
        val mesh = DrawableMesh(rest, rest.map { it / 100f }.toFloatArray(), intArrayOf(0, 1, 2, 0, 2, 3))
        val points = listOf(40f to 0f, 40f to 30f, 11f to 40f, 49f to 10f, 55f to 16f, 90f to 90f)
        val insertion = SkeletonPointInsertion(mesh, rest, points.size)
        for ((x, y) in points) insertion.insert(x, y)
        val (edit, frame) = requireNotNull(insertion.result())
        val reference = requireNotNull(MeshRefinementOps.insertPoints(mesh, rest, points, extend = false, edgeSnap = .5f))
        val expected = reference.result.edit
        assertContentEquals(expected.newMesh.positions, edit.newMesh.positions)
        assertContentEquals(expected.newMesh.uvs, edit.newMesh.uvs)
        assertContentEquals(expected.newMesh.indices, edit.newMesh.indices)
        assertContentEquals(reference.frame, frame)
        for ((i, source) in expected.vertexSources.withIndex()) {
            if (source is VertexSource.WeightedOf) {
                val actual = edit.vertexSources[i] as VertexSource.WeightedOf
                assertContentEquals(source.indices, actual.indices)
                assertContentEquals(source.weights, actual.weights)
            } else assertEquals(source, edit.vertexSources[i])
        }
        val created = (mesh.vertexCount until edit.newMesh.vertexCount).toSet()
        assertContentEquals(MeshRefinementOps.flipTowardDelaunay(edit.newMesh, frame, created, uvTolerance = .8f),
            SkeletonJointFlips.refine(edit.newMesh, frame, created, .8f))
    }
}
