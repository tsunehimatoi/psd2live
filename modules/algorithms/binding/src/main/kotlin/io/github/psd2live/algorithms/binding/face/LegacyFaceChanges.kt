/** Lowers a local legacy face binding transition into modifier model changes. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierFieldChange
import io.github.psd2live.core.modifier.ModifierModelChanges
import io.github.psd2live.core.modifier.ModifierObjectChanges
import io.github.psd2live.core.modifier.ModifierObjectUpdate
import io.github.psd2live.format.model.RigIR

/** Lowers the local face transition after shared authored residual composition. */
object LegacyFaceChanges {
    fun lower(input: RigIR, before: RigIR, result: RigIR): ModifierModelChanges {
        val after = result
        require(before.parts == after.parts && before.rootChildren == after.rootChildren && before.rootPart == after.rootPart)
        require(before.glues == after.glues && before.authoring.paths == after.authoring.paths &&
            before.authoring.vertexGroups == after.authoring.vertexGroups)
        val oldIds = before.parameters.mapTo(hashSetOf()) { it.id }
        require(after.parameters.filter { it.id in oldIds } == before.parameters) { "Face binding must preserve parameter order" }
        val deformers = updates(input.deformers, before.deformers, after.deformers) { it.id }
        val meshes = updates(input.meshes, before.meshes, after.meshes) { it.id }
        return ModifierModelChanges(
            parameters = ModifierObjectChanges(added = after.parameters.filter { it.id !in oldIds }),
            deformers = ModifierObjectChanges(updated = deformers),
            meshes = ModifierObjectChanges(updated = meshes),
            parameterLinks = field(input.parameterLinks, after.parameterLinks),
            parameterTree = field(input.parameterTree, after.parameterTree),
            renderRoot = field(input.renderRoot, after.renderRoot),
        )
    }

    private fun <I : Any, K> updates(original: List<I>, before: List<I>, after: List<I>,
                                     id: (I) -> K): List<ModifierObjectUpdate<I>> {
        require(original.size == before.size && before.size == after.size)
        return before.indices.mapNotNull { index ->
            val old = before[index]
            val next = after[index]
            if (old === next) return@mapNotNull null
            require(id(old) == id(next)) { "Face binding must preserve object identities and order" }
            val expected = original[index]
            if (expected == next) null else ModifierObjectUpdate(expected, next)
        }
    }

    private fun <T> field(before: T, after: T) = if (before == after) null else ModifierFieldChange(before, after)
}
