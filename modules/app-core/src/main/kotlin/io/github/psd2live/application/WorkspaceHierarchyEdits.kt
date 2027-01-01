package io.github.psd2live.application

import kotlinx.serialization.json.*
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.PuppetModel

/**
 * The hierarchy drag as one ordered structure journal edit: a mesh binds with space=canvas and keeps its place, a
 * deformer moves with space=local. Old v1 parentOverrides stay in the document
 * and keep applying while the rig is built, before any journal edit replays; new drags never write them.
 */
object WorkspaceHierarchyEdits {
    /** Null when [childId] already hangs under [parentId]. The journal candidate validates cycles and parents. */
    fun reparent(puppet: PuppetModel, childId: String, parentId: String?): JsonObject? {
        val deformer = puppet.deformers.firstOrNull { it.id.raw == childId }
        val drawable = puppet.drawables.firstOrNull { it.id.raw == childId }
        val current = deformer?.let { it.parent?.raw } ?: drawable?.parentDeformerId?.raw
        if (deformer == null && drawable == null) throw IllegalArgumentException("Object not found: $childId")
        if (current == parentId) return null
        return buildJsonObject {
            // A mesh binds to another deformer; a deformer moves within the deformer tree. A dragged mesh stays
            // where it shows: its local positions mean pixels under the root or a rotation and lattice fractions
            // under a warp, so keeping them would throw it off the canvas or shrink it to a speck.
            put("action", if (deformer != null) "move" else "bind")
            put("kind", when (deformer) { null -> "mesh"; is Deformer.Warp -> "warp"; else -> "rotation" })
            put("id", childId); put("parent_id", parentId); put("space", if (deformer != null) "local" else "canvas")
        }
    }

    fun journal(edit: JsonObject): JsonArray = buildJsonArray {
        add(buildJsonObject { put("op", "structure"); putJsonArray("edits") { add(edit) } })
    }

    /**
     * Legacy display overrides layered over a built rig; returns [parentOverrides] directly now that scene edits
     * update deformer bindings directly.
     */
    fun displayParentOverrides(parentOverrides: Map<String, String?>, edits: List<JsonObject> = emptyList(),
                               history: List<JsonObject> = emptyList()): Map<String, String?> {
        if (parentOverrides.isEmpty()) return parentOverrides
        val combined = edits + history.filter { it["op"]?.jsonPrimitive?.contentOrNull == "structure" }
            .flatMap { command -> (command["edits"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject } }
        val reparented = combined.filter { it["action"]?.jsonPrimitive?.contentOrNull in setOf("bind", "move") &&
            it["kind"]?.jsonPrimitive?.contentOrNull in setOf("mesh", "warp", "rotation") }
            .mapNotNullTo(HashSet()) { it["id"]?.jsonPrimitive?.contentOrNull }
        return if (reparented.none { it in parentOverrides }) parentOverrides else parentOverrides - reparented
    }
}
