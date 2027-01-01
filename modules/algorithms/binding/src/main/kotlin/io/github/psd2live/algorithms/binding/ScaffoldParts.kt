package io.github.psd2live.algorithms.binding

import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.GroupMode
import io.github.psd2live.format.model.Part

/** Builds the source organization tree in the same order used by binding identities. */
object ScaffoldParts {
    enum class Slot(val id: String, val label: String) {
        BACK_HAIR("PartHairBack", "model.part.backHair"),
        FACE("PartFace", "model.part.face"),
        FRONT_HAIR("PartHairFront", "model.part.frontHair"),
        ACCESSORIES("PartHeadAccessories", "model.part.headAccessories"),
        EXTRA("PartExtra", "model.part.extra"),
        BODY("PartBody", "model.part.body"),
        UNKNOWN("PartBody", "model.part.body"),
    }

    data class Material(val id: String, val slot: Slot, val sourceOrder: Int)
    data class Result(val parts: List<Part>, val rootChildren: List<ChildRef>)

    fun build(materials: List<Material>, label: (String) -> String): Result {
        val children = materials.sortedBy { it.sourceOrder }.groupBy { it.slot }
        fun childrenOf(slot: Slot) = children[slot].orEmpty().map { ChildRef.MeshRef(it.id) }
        val head = "PartHead"
        val headSlots = listOf(Slot.BACK_HAIR, Slot.FACE, Slot.FRONT_HAIR, Slot.ACCESSORIES)
        val parts = buildList {
            add(Part(head, label("model.part.head"), headSlots.map { ChildRef.PartRef(it.id) }, groupMode = GroupMode.PASS_THROUGH))
            for (slot in headSlots + listOf(Slot.EXTRA, Slot.BODY)) {
                val drawables = childrenOf(slot) + if (slot == Slot.BODY) childrenOf(Slot.UNKNOWN) else emptyList()
                add(Part(slot.id, label(slot.label), drawables, groupMode = GroupMode.PASS_THROUGH))
            }
        }
        return Result(parts, listOf(head, Slot.EXTRA.id, Slot.BODY.id).map { ChildRef.PartRef(it) })
    }
}
