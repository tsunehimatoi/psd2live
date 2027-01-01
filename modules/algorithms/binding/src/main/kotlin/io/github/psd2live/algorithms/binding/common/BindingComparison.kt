/** Caches structural RigIR indices to detect mask-only changes during binding comparison. */
package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.Deformer
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import java.util.IdentityHashMap

/** Candidate-local structural comparisons; inputs must remain immutable for this cache's lifetime. */
class BindingComparison {
    private class Index(model: RigIR) {
        val meshes: Map<String, Mesh> = model.meshes.associateBy { it.id }
        val deformers: Map<String, Deformer> = model.deformers.associateBy { it.id }
    }
    private val models = IdentityHashMap<RigIR, Index>()

    /** Compares the complete target mesh except clipping, and every specified ancestor. */
    fun onlyMasksChange(before: RigIR, after: RigIR, target: String, branch: Set<String>): Boolean {
        val a = models.getOrPut(before) { Index(before) }
        val b = models.getOrPut(after) { Index(after) }
        val old = a.meshes.getValue(target)
        val next = b.meshes.getValue(target)
        if (old.copy(maskedBy = next.maskedBy, invertMask = next.invertMask) != next) return false
        return branch.all { a.deformers[it] == b.deformers[it] }
    }
}
