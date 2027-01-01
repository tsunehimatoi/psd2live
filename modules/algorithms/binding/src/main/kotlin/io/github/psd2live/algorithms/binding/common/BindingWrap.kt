/** Provides cycle-safe ancestor queries and lossless wrapper deformer insertion for bindings. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.core.modifier.ModifierEvaluationInput
import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR

/**
 * Standardized parent-wrapping and ancestor-query protocol for binding algorithms.
 *
 * Replaces fragile hardcoded direct-parent equality checks (`mesh.parent == canonicalParent`) and
 * prefix checks (`parent?.startsWith("DeformMouthShape")`) with cycle-safe ancestor queries and
 * lossless wrapper insertion between a target mesh and its CURRENT parent.
 */
internal object BindingWrap {

    /** Exact direct-parent check for fast paths where no intermediate wrapper exists. */
    fun isDirectParent(currentParent: String?, expectedParent: String?): Boolean =
        currentParent == expectedParent

    /** Returns true when [expectedId] is [parentId] itself or any ancestor along [parents] (cycle-safe). */
    fun hasAncestor(parents: Map<String, String?>, parentId: String?, expectedId: String?): Boolean {
        if (expectedId == null) return true
        var current = parentId
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            if (current == expectedId) return true
            current = parents[current]
        }
        return false
    }

    /** Returns true when [expectedId] is [parentId] itself or an ancestor in [model.deformers]. */
    fun hasAncestor(model: RigIR, parentId: String?, expectedId: String?): Boolean {
        if (expectedId == null) return true
        if (parentId == expectedId) return true
        return hasAncestor(model.deformers.associate { it.id to it.parent }, parentId, expectedId)
    }

    /** Returns true when [expectedId] is [parentId] itself or an ancestor reachable through [input]. */
    fun hasAncestor(input: ModifierEvaluationInput, parentId: String?, expectedId: String?): Boolean {
        if (expectedId == null) return true
        var current = parentId
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            if (current == expectedId) return true
            current = input.deformer(current)?.parent
        }
        return false
    }

    /** Returns true when [expectedId] is [parentId] itself or present in a pre-collected ancestor [branch]. */
    fun hasAncestor(branch: List<Deformer>, parentId: String?, expectedId: String?): Boolean {
        if (expectedId == null) return true
        if (parentId == expectedId) return true
        return hasAncestor(branch.associate { it.id to it.parent }, parentId, expectedId)
    }

    /** Returns true when [parentId] or any ancestor in [deformers] is contained in [expectedIds]. */
    fun hasAnyAncestor(deformers: Map<String, Deformer>, parentId: String?, expectedIds: Set<String>): Boolean {
        if (expectedIds.isEmpty()) return false
        var current = parentId
        val visited = HashSet<String>()
        while (current != null) {
            require(visited.add(current)) { "Cyclic deformer parent branch at $current" }
            if (current in expectedIds) return true
            current = deformers[current]?.parent
        }
        return false
    }

    /** Returns true when [parentId] or any ancestor in [parents] has an ID starting with [prefix]. */
    fun hasAncestorWithPrefix(parents: Map<String, String?>, parentId: String?, prefix: String): Boolean {
        var current = parentId
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            if (current.startsWith(prefix)) return true
            current = parents[current]
        }
        return false
    }

    /** Returns true when [parentId] or any ancestor in [deformers] has an ID starting with [prefix]. */
    @JvmName("hasDeformerAncestorWithPrefix")
    fun hasAncestorWithPrefix(deformers: Map<String, Deformer>, parentId: String?, prefix: String): Boolean {
        var current = parentId
        val visited = HashSet<String>()
        while (current != null && visited.add(current)) {
            if (current.startsWith(prefix)) return true
            current = deformers[current]?.parent
        }
        return false
    }

    /** Collects the cycle-safe ancestor chain starting at [parentId] from [input]. */
    fun branchFrom(
        input: ModifierEvaluationInput,
        parentId: String?,
        checkpoint: () -> Unit = {},
    ): List<Deformer> = buildList {
        val seen = HashSet<String>()
        var current = parentId
        while (current != null) {
            checkpoint()
            require(seen.add(current)) { "Cyclic parent deformer chain at $current" }
            val deformer = requireNotNull(input.deformer(current)) { "Missing parent deformer: $current" }
            add(deformer)
            current = deformer.parent
        }
    }

    /**
     * Reparents [warp] from [anchor] into [destination] losslessly, or returns [warp] directly
     * when [destination] already equals [anchor].
     */
    fun reparentSafely(
        model: RigIR,
        sample: Mesh,
        warp: Deformer.Warp,
        anchor: String?,
        destination: String?,
        scratch: String,
        checkpoint: () -> Unit = {},
    ): Deformer.Warp =
        if (isDirectParent(destination, anchor)) warp
        else BindingFrames.reparent(model, sample, warp, anchor, destination, scratch, checkpoint)

    /**
     * Re-hangs [mesh] under [wrapper] (whose `parent` is already [mesh.parent]) and carries
     * rest positions, keyform offsets, and blend shapes into [wrapper]'s local space losslessly.
     */
    fun carriedToWrapper(
        model: RigIR,
        mesh: Mesh,
        wrapper: Deformer.Warp,
        checkpoint: () -> Unit = {},
    ): Mesh {
        val staged = model.copy(
            deformers = model.deformers + wrapper,
            meshes = model.meshes.map { if (it.id == mesh.id) it.copy(parent = wrapper.id) else it },
        )
        return BindingFrames.carriedToParent(model, staged, mesh.id, checkpoint).meshes.single { it.id == mesh.id }
    }

    /**
     * Inserts [wrapperDeformer] cleanly between [target] and its CURRENT parent (`target.parent`).
     *
     * When [wrapperDeformer] was built in [anchor]'s coordinate frame and `target.parent != anchor`,
     * [wrapperDeformer] is first reparented into `target.parent` via [reparentSafely] so intermediate
     * wrappers inserted by upstream modifiers or users are preserved rather than bypassed.
     * Then [target] is re-hung under the positioned wrapper and carried into its local space losslessly.
     */
    fun wrapBetween(
        model: RigIR,
        target: Mesh,
        wrapperDeformer: Deformer.Warp,
        anchor: String? = wrapperDeformer.parent,
        scratch: String = "${wrapperDeformer.id}:wrap-frame",
        checkpoint: () -> Unit = {},
    ): Pair<Mesh, Deformer.Warp> {
        require(model.deformers.none { it.id == wrapperDeformer.id }) {
            "Wrapper deformer ID collision: ${wrapperDeformer.id}"
        }
        val positioned = reparentSafely(model, target, wrapperDeformer, anchor, target.parent, scratch, checkpoint)
        val carried = carriedToWrapper(model, target, positioned, checkpoint)
        return carried to positioned
    }
}
