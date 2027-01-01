/** Recovers rig-space rest vertex positions from an incoming RigIR mesh through optional carriers. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.format.eval.meshSpaceMapping
import io.github.psd2live.format.model.*

/**
 * Derives rig-space vertex positions directly from an incoming [Mesh]'s [MeshGeometry], so downstream
 * binding modifiers operate on the live RigIR mesh instead of re-deriving raw PSD meshes and asserting
 * exact topology/floating-point equality.
 */
internal object IncomingRigMesh {
    /**
     * Un-normalizes [mesh]'s rest vertices from [expectedParent]'s [frame] into rig space.
     * When [expectedParent] is null, the mesh's positions are already in rig/canvas space.
     */
    fun rigPositions(
        mesh: Mesh,
        frame: Bounds,
        expectedParent: String?,
        checkpoint: () -> Unit = {},
    ): FloatArray {
        val geometry = requireNotNull(mesh.geometry) { "Missing geometry for mesh ${mesh.id}" }
        val positions = geometry.positions
        require(positions.size >= 2 && positions.size % 2 == 0) { "Invalid geometry positions for mesh ${mesh.id}" }
        val width = frame.width.coerceAtLeast(1e-4f)
        val height = frame.height.coerceAtLeast(1e-4f)
        return FloatArray(positions.size) { i ->
            if (i % 1024 == 0) checkpoint()
            val value = positions[i]
            if (expectedParent == null) value
            else if (i % 2 == 0) frame.left + value * width
            else frame.top + value * height
        }
    }

    /**
     * Recovers [mesh]'s rest vertices in [expectedParent]'s rig [frame] even when an upstream modifier
     * inserted one or more lowered carrier deformers between [mesh] and [expectedParent].
     */
    fun rigPositionsThroughCarrier(
        input: ModifierEvaluationInput,
        mesh: Mesh,
        frame: Bounds,
        expectedParent: String?,
        branch: List<Deformer> = input.parentsOfMesh(mesh.id),
        checkpoint: () -> Unit = {},
    ): FloatArray {
        if (mesh.parent == expectedParent) return rigPositions(mesh, frame, expectedParent, checkpoint)
        val geometry = requireNotNull(mesh.geometry) { "Missing geometry for mesh ${mesh.id}" }
        val positions = geometry.positions
        require(positions.size >= 2 && positions.size % 2 == 0) { "Invalid geometry positions for mesh ${mesh.id}" }
        val carrierChain = ArrayList<Deformer>()
        for (deformer in branch) {
            if (deformer.id == expectedParent) break
            carrierChain += deformer
        }
        if (carrierChain.isEmpty()) return rigPositions(mesh, frame, expectedParent, checkpoint)
        val detached = carrierChain.mapIndexed { idx, deformer ->
            if (idx != carrierChain.lastIndex) deformer
            else when (deformer) {
                is Deformer.Warp -> deformer.copy(parent = null)
                is Deformer.Rotation -> deformer.copy(parent = null)
            }
        }
        val carrierModel = RigIR(input.canvas, input.parameters, meshes = listOf(mesh), deformers = detached)
        val mapping = requireNotNull(meshSpaceMapping(carrierModel, emptyMap(), mesh.id)) {
            "Cannot resolve carrier space for mesh ${mesh.id}"
        }
        val inParent = mapping.localToWorld(positions.shared())
        val width = frame.width.coerceAtLeast(1e-4f)
        val height = frame.height.coerceAtLeast(1e-4f)
        return FloatArray(inParent.size) { i ->
            if (i % 1024 == 0) checkpoint()
            // localToWorld negates Y from canvas/parent coordinates.
            val coord = if (i % 2 == 0) inParent[i] else -inParent[i]
            if (expectedParent == null) coord
            else if (i % 2 == 0) frame.left + coord * width
            else frame.top + coord * height
        }
    }
}
