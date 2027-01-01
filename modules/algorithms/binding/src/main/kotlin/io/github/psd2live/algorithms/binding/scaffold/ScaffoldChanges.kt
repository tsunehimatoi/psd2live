/** Diffs scaffold binding results into `ModifierModelChanges` without mutating non-target meshes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR

internal object ScaffoldChanges {
    class Writes {
        val addedParts = HashSet<String>()
        val updatedParts = HashSet<String>()
        val addedDeformers = HashSet<String>()
        val meshes = HashSet<String>()
    }

    fun build(
        input: RigIR, instance: RigModifierInstance, checkpoint: () -> Unit,
        bind: (RigIR, Writes) -> RigIR,
    ): ModifierModelChanges {
        checkpoint()
        val targetIds = instance.targets.mapTo(HashSet()) { it.id }
        val targetMeshes = input.meshes.filter { it.id in targetIds }
        val targets = targetMeshes.associateBy { it.id }
        // RenderRootDerive uses drawable IDs in source order. Group appearance comes from Parts;
        // the original IR retains every non-target mesh and its drawing channels.
        val scaffoldInput = RigIR(
            canvas = input.canvas,
            parameters = input.parameters,
            parts = input.parts,
            rootChildren = input.rootChildren,
            rootPart = input.rootPart,
            deformers = input.deformers,
            meshes = input.meshes.map { mesh ->
                checkpoint()
                targets[mesh.id] ?: Mesh(mesh.id, mesh.name, null, geometry = null, offsets = null, drawOrder = mesh.drawOrder)
            },
        )
        val writes = Writes()
        val bound = bind(scaffoldInput, writes)
        val partById = input.parts.filter { it.id in writes.updatedParts }.associateBy { it.id }
        val updatedParts = bound.parts.mapNotNull { part ->
            val before = partById[part.id] ?: return@mapNotNull null
            checkpoint()
            val after = before.copy(children = part.children)
            if (before == after) null else ModifierObjectUpdate(before, after)
        }
        val updatedMeshes = bound.meshes.mapNotNull { mesh ->
            if (mesh.id !in writes.meshes) return@mapNotNull null
            checkpoint()
            val before = targets.getValue(mesh.id)
            val after = before.copy(parent = mesh.parent, geometry = mesh.geometry, offsets = mesh.offsets, shapes = mesh.shapes)
            if (before == after) null else ModifierObjectUpdate(before, after)
        }
        checkpoint()
        return ModifierModelChanges(
            parts = ModifierObjectChanges(added = bound.parts.filter { it.id in writes.addedParts }, updated = updatedParts),
            deformers = ModifierObjectChanges(added = bound.deformers.filter { it.id in writes.addedDeformers }),
            meshes = ModifierObjectChanges(updated = updatedMeshes),
            rootChildren = change(input.rootChildren, bound.rootChildren),
            renderRoot = change(input.renderRoot, bound.renderRoot),
        )
    }

    private fun <T> change(before: T, after: T): ModifierFieldChange<T>? =
        if (before == after) null else ModifierFieldChange(before, after)
}
