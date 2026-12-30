package io.github.psd2live.application

import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.project.WorkspaceDocument

/** Limit the gate to the authoring families covered by the geometry safety contract. */
internal object WorkspaceGeometrySafety {
    val operations = setOf("rig_deform", "keyform_apply", "rig_edit_structure", "object_edit_appearance",
        "canvas_warp", "canvas_rotation", "canvas_glue", "canvas_topology", "canvas_deform_stroke", "path_deform", WorkspaceMaterialEdits.PLACE)

    fun changed(before: WorkspaceDocument, after: WorkspaceDocument): Boolean {
        if (WorkspaceMeshPointEdits.appended(before, after)) return true
        return before.scene != after.scene
    }

    /** Returns null to evaluate every target cleanly against the committed scene. */
    fun scope(before: WorkspaceDocument, after: WorkspaceDocument): Set<String>? = null

    /** Returns null to evaluate every target cleanly against the committed overlay. */
    fun scope(before: RigEditOverlay, after: RigEditOverlay): Set<String>? = null
}
