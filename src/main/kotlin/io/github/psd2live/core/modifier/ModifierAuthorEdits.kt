package io.github.psd2live.core.modifier

import io.github.psd2live.format.model.Canvas
import io.github.psd2live.format.model.RigIR
import kotlinx.serialization.json.JsonObject

/** An ordinary authoring stage; its existing override journal carries edits, while generators remain live. */
internal object ModifierAuthorEdits {
    const val TYPE = "author/adjustments"

    fun append(stack: RigModifierStack, targets: List<ModifierTarget>): RigModifierStack =
        insert(stack, targets)

    /** Insert an explicit, reorderable manual-adjustment stage at [index] (or at the end when null). */
    fun insert(
        stack: RigModifierStack,
        targets: List<ModifierTarget>,
        id: String? = null,
        index: Int? = null,
        config: JsonObject = JsonObject(emptyMap()),
    ): RigModifierStack {
        val next = stack.add(TYPE, 1, targets, config = config, presetGroup = "author_edits", id = id)
        val instance = next.instances.last()
        // An identity materialized stage has no frozen generator output or upstream read dependency.
        // Only its ordinary override journal modifies the current input, using the same replay as canvas edits.
        val empty = AppliedModifierNode.encode(RigIR(Canvas(1f, 1f), emptyList()))
        val node = AppliedModifierNode(empty, empty, instance.capability(provides = emptySet()), emptySet(), emptyMap(),
            setOf("mesh", "deformer", "part", "parameter", "hierarchy", "relations", "bone", "surfaceSlice"), null, reads = emptyList())
        val attached = next.copy(appliedNodes = next.appliedNodes + (instance.id to node))
        return if (index == null) attached else attached.move(instance.id, index.coerceIn(0, attached.instances.lastIndex))
    }

    /** Reuse or extend the terminal non-baseline author adjustment stage so consecutive post-modifier edits coalesce cleanly. */
    fun ensureTerminal(stack: RigModifierStack, targets: List<ModifierTarget>): Pair<RigModifierStack, String> {
        val normalized = targets.distinct()
        val last = stack.instances.lastOrNull()
        if (last != null && last.type == TYPE && last.enabled && last.id in stack.appliedNodes &&
            stack.overrides[last.id].orEmpty().none { "mesh_baseline" in it }) {
            if (last.targets.containsAll(normalized)) return stack to last.id
            val merged = (last.targets + normalized).distinct()
            val updatedInstance = last.copy(targets = merged)
            val updatedNode = stack.appliedNodes.getValue(last.id).let { node ->
                node.copy(capability = node.capability.copy(targets = merged))
            }
            val next = stack.copy(
                instances = stack.instances.dropLast(1) + updatedInstance,
                appliedNodes = stack.appliedNodes + (last.id to updatedNode),
            )
            return next to last.id
        }
        val appended = append(stack, normalized)
        return appended to appended.instances.last().id
    }

    /**
     * Reuse or insert an explicit manual-adjustment stage immediately after [afterId] (or reuse [afterId]
     * itself when it is already an enabled non-baseline manual stage). Keeps procedural modifiers free of
     * hidden overrides while preserving deterministic evaluation order.
     */
    fun ensureAfter(stack: RigModifierStack, afterId: String, targets: List<ModifierTarget>): Pair<RigModifierStack, String> {
        val normalized = targets.distinct()
        val idx = stack.index(afterId)
        val at = stack.instances[idx]
        fun reusable(inst: RigModifierInstance?): Boolean =
            inst != null && inst.type == TYPE && inst.enabled && inst.id in stack.appliedNodes &&
                stack.overrides[inst.id].orEmpty().none { "mesh_baseline" in it }
        fun expand(index: Int): Pair<RigModifierStack, String> {
            val inst = stack.instances[index]
            if (inst.targets.containsAll(normalized)) return stack to inst.id
            val merged = (inst.targets + normalized).distinct()
            val updatedInstance = inst.copy(targets = merged)
            val updatedNode = stack.appliedNodes.getValue(inst.id).let { node ->
                node.copy(capability = node.capability.copy(targets = merged))
            }
            val next = stack.copy(
                instances = stack.instances.toMutableList().apply { set(index, updatedInstance) },
                appliedNodes = stack.appliedNodes + (inst.id to updatedNode),
            )
            return next to inst.id
        }
        if (reusable(at)) return expand(idx)
        val following = stack.instances.getOrNull(idx + 1)
        if (reusable(following)) return expand(idx + 1)
        val inserted = insert(stack, normalized, index = idx + 1)
        return inserted to inserted.instances[idx + 1].id
    }
}
