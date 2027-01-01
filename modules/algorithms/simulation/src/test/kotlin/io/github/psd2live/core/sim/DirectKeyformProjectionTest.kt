/**
 * Verifies SimSpace keyform projection maps world-space deltas accurately through
 * a curved warp deformer while keeping rest vertices fixed.
 */
package io.github.psd2live.core.sim

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DirectKeyformProjectionTest {
    @Test fun largeKeyFollowsTheCurvedParentAndLeavesRestVerticesFixed() {
        val local = floatArrayOf(0.2f, 0.2f, 0.8f, 0.25f, 0.35f, 0.85f)
        val warp = Deformer.Warp("warp", "Warp", null, null, 1, 1, true,
            KeyGrid.single(LatticePoints(Floats.values(10f, 5f, 110f, 10f, 0f, 118f, 196f, 172f))))
        val mesh = Mesh("hem", "Hem", warp.id,
            geometry = MeshGeometry(Floats.of(local), Floats.of(local), Ints.values(0, 1, 2)), offsets = null)
        val model = RigIR(Canvas(200f, 200f), emptyList(), deformers = listOf(warp), meshes = listOf(mesh))
        val scene = SimScene.build(model, RigSimEdit("sim", "Hem", SimKind.CLOTH, listOf(mesh.id)))
        val space = SimSpace(model, scene)
        val map = requireNotNull(meshSpaceMapping(model, emptyMap(), mesh.id))
        val rest = map.localToWorld(local)
        val target = map.localToWorld(floatArrayOf(0.2f, 0.2f, 0.54f, 0.56f, 0.72f, 0.65f))
        val delta = space.fromPx(FloatArray(rest.size) { target[it] - rest[it] })
        val replay = map.localToWorld(FloatArray(local.size) { local[it] + delta[it] })
        assertTrue(delta[0] == 0f && delta[1] == 0f)
        for (k in target.indices) assertEquals(target[k], replay[k], 0.11f)
    }
}
