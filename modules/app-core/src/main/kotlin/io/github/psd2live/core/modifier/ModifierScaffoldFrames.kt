/** Resolves canonical scaffold deformer frames against the live graph, including applied providers and legacy IDs. */
package io.github.psd2live.core.modifier

import io.github.psd2live.rig.model.DeformerId

/** Resolve a canonical frame against the live graph, including applied providers and older per-mesh IDs. */
class ModifierScaffoldFrames(stack: RigModifierStack, private val liveId: (String) -> DeformerId?) {
    private val providers = stack.instances.filter { it.enabled && it.type == RigSourceModifiers.SCAFFOLD } +
        stack.appliedCapabilities.mapNotNull { capability ->
            if (capability.type != RigSourceModifiers.SCAFFOLD || capability.id == null) null
            else RigModifierInstance(capability.id, capability.type, capability.version, capability.targets,
                outputAliases = capability.outputAliases)
        }

    fun resolve(canonical: DeformerId, preferredTargets: List<String> = emptyList()): DeformerId? {
        liveId(canonical.raw)?.let { return it }
        val frames = providers.flatMap { provider ->
            provider.targets.mapNotNull { target ->
                val id = RigSourceModifiers.deformerId(provider, target.id, canonical.raw)
                liveId(id)?.let { target.id to it }
            }
        }
        val unique = frames.map { it.second }.distinct().singleOrNull()
        return unique ?: preferredTargets.firstNotNullOfOrNull { target ->
            frames.firstOrNull { it.first == target }?.second
        }
    }
}
