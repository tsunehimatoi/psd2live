/** Applies initial preset selection to an empty source modifier stack after artwork import. */
package io.github.psd2live.application

import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.project.config
import io.github.psd2live.document.settings.WorkspaceSettingsCodec
import kotlinx.serialization.json.*

/** Finish source import after artwork splitting/naming, without replacing any existing bindings. */
object WorkspacePresetInitialize {
    fun apply(document: WorkspaceDocument, request: JsonObject, work: WorkspaceRasterWork,
              draftInputs: WorkspaceModifierDraftInputs? = null): WorkspaceDocument {
        val mode = WorkspaceInitialModifiers.valueOf(request.getValue("modifiers").jsonPrimitive.content.uppercase())
        val preset = request["preset"]?.let { Json.decodeFromJsonElement(WorkspaceInitialPreset.serializer(), it) }
        val (candidate, choices) = prepare(document, mode, preset)
        return if (choices == null) candidate else WorkspacePresetInitialization.create(candidate, work, choices, draftInputs = draftInputs)
    }

    /** Choose bindings and compatible artwork while retaining the imported source and explicit edits. */
    fun prepare(document: WorkspaceDocument, mode: WorkspaceInitialModifiers,
                         preset: WorkspaceInitialPreset? = null): Pair<WorkspaceDocument, WorkspaceInitialPreset?> {
        val stack = RigModifierStack.fromJson(requireNotNull(document.rigEdits.modifierStack) {
            "Initialize presets only on an empty source modifier stack"
        })
        require(stack.instances.isEmpty() && stack.appliedCapabilities.isEmpty() && stack.retiredIds.isEmpty() &&
            stack.overrides.isEmpty() && stack.nextId == 1L && stack.organization.isNullOrEmpty() &&
            document.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) {
            "Initialize presets only before any modifiers have been added or applied; use preset switching for existing projects"
        }
        val choices = WorkspaceInitialPreset.resolveChoices(mode, preset)
        if (choices == null) return document to null
        val config = WorkspaceInitialPreset.applyToConfig(mode, choices, document.config())
        return WorkspaceMouthArtwork.prepare(document.copy(settings = WorkspaceSettingsCodec.encode(config))) to choices
    }
}
