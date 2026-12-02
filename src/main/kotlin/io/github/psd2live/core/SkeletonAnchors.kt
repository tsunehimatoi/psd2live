package io.github.psd2live.core

import kotlinx.serialization.json.*
import io.github.psd2live.algorithms.binding.BodyStance
import io.github.psd2live.core.SkeletonRig.bodyId
import io.github.psd2live.core.SkeletonRig.breathId
import io.github.psd2live.core.SkeletonRig.headRotationId
import io.github.psd2live.core.SkeletonRig.legRoles
import io.github.psd2live.core.SkeletonRig.legs
import org.umamo.runtime.model.DeformerId
import org.umamo.runtime.model.PuppetModel

/**
 * The deformer a limb bone with no limb parent hangs from. Bones on the head turn with the head Z
 * rotation, and a leg stands in the legs warp; any other limb of a body half hangs from that half's
 * warp, so it rides every bend of the body chain down to there. Without one, an upper limb takes the
 * breath warp and anything else the body warp.
 */
internal fun attachDeformer(model: PuppetModel, spec: SkeletonSpec, bone: SkeletonBone, bends: Map<String, DeformerId>): DeformerId? {
    when (val anchor = spec.attachment) {
        BoneAttachment.CanvasAnchor -> return null
        is BoneAttachment.DeformerAnchor -> return DeformerId(anchor.id)
        is BoneAttachment.SemanticSlot -> when (anchor.slot) {
            "head.pivot" -> return headRotationId
            "body.legs" -> return BodyStance.legsWarpId
        }
    }
	val lineage = generateSequence(bone) { it.parentId?.let(spec::bone) }
	val present = model.deformers.mapTo(HashSet()) { it.id }
	if (lineage.any { it.role == BoneRole.HEAD } && headRotationId in present) return headRotationId
	if (lineage.any { it.role in legRoles } && BodyStance.legsWarpId in present) return BodyStance.legsWarpId
	val body = lineage.firstOrNull { it.role.body }
	body?.let { bends[it.id] }?.let { return it }
	return if (body?.role == BoneRole.UPPER_BODY && breathId in present) breathId else bodyId
}


/** The coordinate space of roots without a skeletal parent. Absent in legacy documents. */
sealed interface BoneAttachment {
    data object CanvasAnchor : BoneAttachment
    data class DeformerAnchor(val id: String) : BoneAttachment { init { require(id.isNotBlank()) } }
    data class SemanticSlot(val slot: String = "body.torso") : BoneAttachment {
        init { require(slot in setOf("body.torso", "body.legs", "head.pivot")) }
    }

    fun toJson(): JsonObject = buildJsonObject {
        when (this@BoneAttachment) {
            CanvasAnchor -> put("kind", "canvas")
            is DeformerAnchor -> { put("kind", "deformer"); put("id", id) }
            is SemanticSlot -> { put("kind", "slot"); put("slot", slot) }
        }
    }

    companion object {
        fun fromJson(json: JsonObject?): BoneAttachment = when (json?.get("kind")?.jsonPrimitive?.content) {
            null -> SemanticSlot()
            "canvas" -> CanvasAnchor
            "deformer" -> DeformerAnchor(json.getValue("id").jsonPrimitive.content)
            "slot" -> SemanticSlot(json.getValue("slot").jsonPrimitive.content)
            else -> error("Unknown skeleton attachment: $json")
        }
    }
}

internal fun BoneAttachment.available(model: PuppetModel): Boolean {
    val id = when (this) {
        BoneAttachment.CanvasAnchor -> return true
        is BoneAttachment.DeformerAnchor -> DeformerId(id)
        is BoneAttachment.SemanticSlot -> when (slot) {
            "head.pivot" -> headRotationId
            "body.legs" -> BodyStance.legsWarpId
            else -> bodyId
        }
    }
    return model.deformers.any { it.id == id }
}
