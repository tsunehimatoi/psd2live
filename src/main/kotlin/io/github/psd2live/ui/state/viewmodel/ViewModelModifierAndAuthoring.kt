/** ViewModel extensions for modifier stack actions, generation updates, authoring edits, and parameter panel structure. */
package io.github.psd2live.ui.state

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceProjectSnapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.psd2live.application.WorkspaceBackend
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.JsonPrimitive
import io.github.psd2live.rig.edit.freshParameterGroupId
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.PaintSession

internal fun PSD2LiveViewModel.savePaintSessionImpl(session: io.github.psd2live.ui.PaintSession, rebuildMesh: Boolean, preserveSourceRaster: Boolean, summary: String, onCommitted: () -> Unit,) = paint.savePaintSession(session, rebuildMesh, preserveSourceRaster, summary, onCommitted)

internal fun PSD2LiveViewModel.savePaintRaster(
    request: io.github.psd2live.application.WorkspacePaintRaster,
    expected: io.github.psd2live.project.WorkspaceProjectSnapshot?,
    summary: String,
    onCommitted: () -> Unit,
) = paint.savePaintRaster(request, expected, summary, onCommitted)

internal fun PSD2LiveViewModel.applyPaintFillStrokeImpl(options: io.github.psd2live.core.MeshFillStrokeOptions) = paint.applyPaintFillStroke(options)

// --- Objects: copy, cut, paste, mesh duplication, find and replace, ID conversion ([ClipboardController]) ---

internal fun PSD2LiveViewModel.submitShadowEditImpl(summary: String, operation: io.github.psd2live.application.WorkspaceDocumentOperation) {
    val expected = currentWorkspaceState() ?: return
    saveDocumentEdits(expected, summary, listOf(operation)) { error ->
        if (error != null) setErrorMessage(error)
    }
}

internal fun PSD2LiveViewModel.openTurnStylePreviewImpl() : io.github.psd2live.application.WorkspaceTurnStylePreview? {
    val workspace = workspaceBackend as? DesktopWorkspace ?: return null
    val current = _state.value
    if (current.isBusy || current.workspaceEditBusy || current.editorDraftBusy) return null
    val expected = modifierEditState() ?: return null
    val pose = current.parameterValues + _livePose.value.ifEmpty { current.previewParameterValues }.takeIf { current.previewLive }.orEmpty()
    return workspace.host.turnStylePreview(expected, pose, current.effectiveVisibleLayerIds)
        ?: run { setErrorMessage(tr("modifier.stale")); null }
}

internal fun PSD2LiveViewModel.addManualAdjustmentStageImpl(index: Int?, onCreated: (String) -> Unit = {},
    onComplete: (String?) -> Unit = {},) {
    val model = _state.value.previewModel ?: return
    val stack = _state.value.rigEdits.modifierStack?.let(io.github.psd2live.core.modifier.RigModifierStack::fromJson) ?: return
    val newId = stack.peekNextId()
    val selected = selectedObjectTargets()
    val meshTargets = selected.filter { it.startsWith("mesh:") }.map { io.github.psd2live.core.modifier.ModifierTarget("mesh", it.substringAfter(':')) }
    val deformerTargets = selected.filter { it.startsWith("warp:") || it.startsWith("rotation:") }
        .map { io.github.psd2live.core.modifier.ModifierTarget("deformer", it.substringAfter(':')) }
    val targets = (meshTargets + deformerTargets).ifEmpty {
        model.authored.rig.puppet.drawables.filter { it.mesh != null }.map { io.github.psd2live.core.modifier.ModifierTarget("mesh", it.id.raw) }
    }
    if (targets.isEmpty()) return
    editModifier("modifier_add", kotlinx.serialization.json.buildJsonObject {
        put("id", newId)
        put("type", io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE)
        put("config", kotlinx.serialization.json.JsonObject(emptyMap()))
        index?.let { put("index", it.coerceIn(0, stack.instances.size)) }
        put("targets", kotlinx.serialization.json.JsonArray(targets.map { target ->
            kotlinx.serialization.json.buildJsonObject {
                put("kind", target.kind)
                put("id", target.id)
            }
        }))
    }) { failure ->
        if (failure == null) {
            onCreated(newId)
            changeGeometryEditStage("modifier:$newId")
        }
        onComplete(failure)
    }
}

internal fun PSD2LiveViewModel.freezeEvaluatedIrImpl(onComplete: (String?) -> Unit = {}) {
    editModifier("modifier_freeze_ir", kotlinx.serialization.json.JsonObject(emptyMap()), onComplete = onComplete)
}

internal fun PSD2LiveViewModel.extractModifierOverridesImpl(instanceId: String, onComplete: (String?) -> Unit = {}) {
    editModifier("modifier_extract_overrides", kotlinx.serialization.json.buildJsonObject {
        put("id", instanceId)
    }, onComplete = onComplete)
}

internal fun PSD2LiveViewModel.pruneOrphanedModifierOverridesImpl(instanceId: String, onComplete: (String?) -> Unit = {}) {
    editModifier("modifier_prune_orphaned_overrides", kotlinx.serialization.json.buildJsonObject {
        put("id", instanceId)
    }, onComplete = onComplete)
}

internal fun PSD2LiveViewModel.applyModifierPrefixImpl(instanceId: String, onComplete: (String?) -> Unit = {}) {
    editModifier("modifier_apply", kotlinx.serialization.json.buildJsonObject {
        put("id", kotlinx.serialization.json.JsonPrimitive(instanceId))
        put("scope", kotlinx.serialization.json.JsonPrimitive("prefix"))
    }, onComplete = onComplete)
}

internal fun PSD2LiveViewModel.applyModifierFixImpl(fix: io.github.psd2live.core.modifier.ModifierFixAction, stack: io.github.psd2live.core.modifier.RigModifierStack?, onComplete: (String?) -> Unit = {},) = modifiers.applyModifierFix(fix, stack, onComplete)

internal fun PSD2LiveViewModel.reportModifierErrorImpl(message: String) {
    setErrorMessage(message)
}

internal fun PSD2LiveViewModel.locateModifierContentImpl(kind: String, id: String) {
    val model = _state.value.previewModel ?: return
    when (kind) {
        "mesh" -> selectLayer(model.rig.ownLayerIdByDrawableId[id] ?: model.rig.layerIdByDrawableId[id] ?: id)
        "deformer", "warp" -> selectDeformer(id)
        "layer" -> selectLayer(id)
        "parameter" -> { setParameterSearchQuery(id); requestSelectDockModule("parameters") }
        "part" -> {
            val parts = model.rig.puppet.parts.associateBy { it.id.raw }
            val meshes = linkedSetOf<String>()
            val seen = hashSetOf<String>()
            fun collect(part: String) {
                if (!seen.add(part)) return
                parts[part]?.children.orEmpty().forEach { child -> when (child) {
                    is io.github.psd2live.rig.model.OrgChild.Part -> collect(child.id.raw)
                    is io.github.psd2live.rig.model.OrgChild.Drawable -> meshes += model.rig.ownLayerIdByDrawableId[child.id.raw] ?: child.id.raw
                } }
            }
            collect(id); if (meshes.isNotEmpty()) selectLayers(meshes)
        }
    }
}

/** Tools > Update Generated Rig is offered once the journal holds a checkpoint storing the generation it came from. */
internal fun PSD2LiveViewModel.canUpdateGenerationImpl(state: PSD2LiveState) : Boolean =
    io.github.psd2live.application.WorkspaceGenerationUpdate.updatable(state.rigEdits)

/** Merges what this build's generators make onto the user's edits through the shared command, as one undoable edit. */
internal fun PSD2LiveViewModel.updateGenerationImpl() = runGenerationUpdateTask("status.generationUpdate.working") { workspace, expected ->
    val port: io.github.psd2live.application.WorkspaceGenerationUpdatePort = workspace
    val result = withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
        expected.projectId, expected.state, MutationAuthor.USER)) {
        port.updateGeneration(requireNotNull(expected.state), MutationAuthor.USER)
    }
    val issues = result.getValue("issues").jsonArray.size
    val message = when {
        !result.getValue("updated").jsonPrimitive.boolean -> tr("status.generationUpdate.unchanged")
        issues == 0 -> tr("status.generationUpdate.done")
        else -> tr("status.generationUpdate.issues", issues)
    }
    message to (if (issues == 0) LogLevel.INFO else LogLevel.WARNING)
}

/**
 * Tools > Preview Generated Rig Update: the same update as a dry run ([io.github.psd2live.application.WorkspaceDocumentPort.previewRegeneration]),
 * reporting whether it would change the rig and what its merge could not carry over, without committing anything.
 */
internal fun PSD2LiveViewModel.previewGenerationUpdateImpl() = runGenerationUpdateTask("status.generationUpdate.previewing") { workspace, expected ->
    val port: io.github.psd2live.application.WorkspaceDocumentPort = workspace
    val result = withContext(Dispatchers.Default) {
        port.previewRegeneration(requireNotNull(expected.state), listOf(io.github.psd2live.application.WorkspaceDocumentOperation(
            io.github.psd2live.application.WorkspaceGenerationUpdate.OP, kotlinx.serialization.json.JsonObject(emptyMap()))))
    }
    val regenerations = result.getValue("checkpoints").jsonArray.map { it.jsonObject }
        .filter { it.getValue("kind").jsonPrimitive.content == "regeneration" }
    val issues = regenerations.flatMap { it.getValue("issues").jsonArray }.map { it.jsonObject.getValue("target").jsonPrimitive.content }
    val message = when {
        regenerations.isEmpty() -> tr("status.generationUpdate.unchanged")
        issues.isEmpty() -> tr("status.generationUpdate.previewClean")
        else -> tr("status.generationUpdate.previewIssues", issues.size, issues.distinct().take(3).joinToString(", "))
    }
    message to (if (issues.isEmpty()) LogLevel.INFO else LogLevel.WARNING)
}

internal fun PSD2LiveViewModel.runGenerationUpdateTask(
    workingStatusKey: String,
    action: suspend (WorkspaceBackend, io.github.psd2live.project.WorkspaceProjectSnapshot) -> Pair<String, LogLevel>,
) {
    val current = _state.value
    if (current.isBusy || current.workspaceEditBusy || !canUpdateGeneration(current)) return
    val workspace = workspaceBackend ?: return
    val expected = workspace.snapshot()
    updateState { it.copy(canvasEditBusy = true, statusText = tr(workingStatusKey)) }
    scope.launch {
        try {
            val (message, level) = action(workspace, expected)
            // The canvas hint covers the status bar while editing: the log keeps the outcome.
            addLog(message, level = level, tag = "Generation")
            updateState { it.copy(statusText = message) }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            setErrorMessage(failure.message ?: tr("status.generationUpdate.failed"))
        } finally {
            updateState { it.copy(canvasEditBusy = false) }
        }
    }
}

internal fun PSD2LiveViewModel.requestCanvasPathToolImpl() {
    editorForFocusedCanvas().activateTool(io.github.psd2live.ui.CanvasTool.CREATE_DEFORM_PATH)
}

/**
 * The editor of the canvas the panels are following. Structural tools stay on that canvas:
 * a preview canvas is switched to its own edit session instead of focusing some other edit canvas
 * and dropping the pick the hierarchy just made.
 */
internal fun PSD2LiveViewModel.editorForFocusedCanvasImpl() : CanvasEditor {
    val current = uiState.value
    val canvas = current.activeCanvas
    if (canvas.mode != CanvasMode.EDIT) {
        val layer = current.selectedLayerId
        val deformer = current.selectedDeformerId
        if (layer != null || deformer != null) {
            updateCanvasPresentation(current.activeWorkspace.id, canvas.id, CanvasMode.EDIT) {
                it.copy(
                    selectedLayerId = layer,
                    selectedDeformerId = if (layer != null) null else deformer,
                )
            }
        }
        setCanvasMode(canvas.id, CanvasMode.EDIT)
    }
    return canvasEditorFor(canvas.id)
}

/** A completed authored gesture hands over frozen poses through the neutral preview port. */
internal fun PSD2LiveViewModel.persistAuthoredPose() {
    val port = workspaceBackend as? io.github.psd2live.application.WorkspacePreviewPort ?: return
    val state = currentWorkspaceState() ?: return
    val current = _state.value
    val poses = mapOf(current.activeWorkspace.id to io.github.psd2live.application.WorkspacePose(
        current.parameterValues.toMap(), current.lockedParameters.toSet()))
    port.commitAuthoredPoses(state, poses)
}

internal fun PSD2LiveViewModel.saveAuthoringEditsImpl(expectedState: String, edits: kotlinx.serialization.json.JsonArray, onComplete: (String?) -> Unit) =
    saveWorkspaceEdit(onComplete) {
        val workspace: io.github.psd2live.application.WorkspaceRigPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
        workspace.authorRig(expectedState, edits, io.github.psd2live.project.MutationAuthor.USER)
    }

internal fun PSD2LiveViewModel.saveDocumentEditsImpl(expectedState: String, summary: String, edits: List<io.github.psd2live.application.WorkspaceDocumentOperation>, onComplete: (String?) -> Unit) =
    saveWorkspaceEdit(onComplete) {
        val workspace: io.github.psd2live.application.WorkspaceDocumentPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
        workspace.applyDocumentEdits(expectedState, summary, edits, io.github.psd2live.project.MutationAuthor.USER)
    }

internal fun PSD2LiveViewModel.saveWorkspaceEdit(onComplete: (String?) -> Unit, mutation: suspend () -> Unit) {
    if (_state.value.workspaceEditBusy || _state.value.editorDraftBusy) { onComplete("An editor operation is still being applied"); return }
    updateState { it.copy(canvasEditBusy = true) }
    scope.launch {
        var busyCleared = false
        try {
            val failure = try {
                withContext(Dispatchers.Default) { mutation() }
                null
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                failure.message ?: "Could not save editor changes"
            }
            // Clear busy before invoking onComplete so callbacks (e.g. an immediate save) see an idle workspace.
            updateState { it.copy(canvasEditBusy = false) }
            busyCleared = true
            // A failed completion callback cannot turn an already committed edit into a rejected one.
            onComplete(failure)
        } finally {
            if (!busyCleared) updateState { it.copy(canvasEditBusy = false) }
            runQueuedProjectSave()
        }
    }
}

// ---- Rig structure, clipping masks & delete modes ([SceneHierarchyController]) ----

internal fun PSD2LiveViewModel.applyRigStaticLiveImpl(token: String, kind: String, id: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) = sceneHierarchy.applyRigStaticLive(token, kind, id, *fields)

internal fun PSD2LiveViewModel.applyRigStructureImpl(action: String, kind: String, id: String, fields: kotlinx.serialization.json.JsonObject) = sceneHierarchy.applyRigStructure(action, kind, id, fields)

internal fun PSD2LiveViewModel.saveParameterDefinitionImpl(action: String, id: String, name: String, min: Float, default: Float, max: Float, parameterKind: io.github.psd2live.document.ParameterKind, /** Whether the value wraps from its maximum back to its minimum (Cubism's parameter repeat). */
	repeat: Boolean, keyEdits: List<kotlinx.serialization.json.JsonObject>, expectedState: String?, parentGroupId: String?, onComplete: (String?) -> Unit,) {
    flushEditorFields()
    val expected = expectedState ?: currentWorkspaceState()
    if (expected == null) { onComplete("Project workspace unavailable"); return }
    require(action in setOf("create", "update", "delete")) { "Unknown parameter action: $action" }
    val definition = io.github.psd2live.application.WorkspaceDocumentOperation("parameter_$action",
        kotlinx.serialization.json.buildJsonObject {
            put("parameter_id", id)
            if (action != "delete") {
                put("name", name); put("min", min); put("default", default); put("max", max)
                put("kind", parameterKind.name)
                put("repeat", repeat)
            }
        })
    val trailing = if (action == "delete") emptyList() else buildList {
        if (action == "create" && parentGroupId != null) add(kotlinx.serialization.json.buildJsonObject {
            put("op", "structure")
            put("edits", kotlinx.serialization.json.JsonArray(listOf(sceneHierarchy.structureEdit("move", "parameter", id,
                kotlinx.serialization.json.buildJsonObject { put("parent_id", parentGroupId) }))))
        })
        addAll(keyEdits)
    }
    val edits = listOf(definition) + if (trailing.isEmpty()) emptyList() else listOf(
        io.github.psd2live.application.WorkspaceDocumentOperation("keyform_apply",
            kotlinx.serialization.json.buildJsonObject { put("changes", kotlinx.serialization.json.JsonArray(trailing)) }))
    saveDocumentEdits(expected, "${action.replaceFirstChar(Char::uppercase)} parameter $id", edits, onComplete)
}

/** Creates a parameter-panel folder (CMO3 CParameterGroup) at the panel root or under [parentGroupId]. */
internal fun PSD2LiveViewModel.createParameterGroupImpl(name: String, parentGroupId: String?) {
    val puppet = _state.value.previewModel?.rig?.puppet ?: return
    val id = puppet.freshParameterGroupId().raw
    applyRigStructure(
        "create",
        "param_group",
        id,
        kotlinx.serialization.json.buildJsonObject {
            put("name", kotlinx.serialization.json.JsonPrimitive(name))
            put("parent_id", parentGroupId?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
        },
    )
}

internal fun PSD2LiveViewModel.renameParameterGroupImpl(groupId: String, name: String) {
    applyRigStructure(
        "rename",
        "param_group",
        groupId,
        kotlinx.serialization.json.buildJsonObject {
            put("name", kotlinx.serialization.json.JsonPrimitive(name))
        },
    )
}

internal fun PSD2LiveViewModel.deleteParameterGroupImpl(groupId: String) {
    applyRigStructure("delete", "param_group", groupId)
}

internal fun PSD2LiveViewModel.setParameterGroupLabelColorImpl(groupId: String, color: io.github.psd2live.rig.model.ParameterLabelColor) {
    applyRigStructure(
        "color",
        "param_group",
        groupId,
        kotlinx.serialization.json.buildJsonObject {
            when (color) {
                io.github.psd2live.rig.model.ParameterLabelColor.None ->
                    put("label_type", kotlinx.serialization.json.JsonPrimitive("UNDEFINED"))
                is io.github.psd2live.rig.model.ParameterLabelColor.Preset ->
                    put("label_type", kotlinx.serialization.json.JsonPrimitive(color.kind.cmo3Name))
                is io.github.psd2live.rig.model.ParameterLabelColor.Custom -> {
                    put("label_type", kotlinx.serialization.json.JsonPrimitive("CUSTOM"))
                    put("color", kotlinx.serialization.json.JsonPrimitive(color.argb))
                }
            }
        },
    )
}

/**
 * Moves a parameter or folder in the panel tree. [parentGroupId] null = root; [beforeId] null = append.
 * Flat parameter order is rewritten to tree preorder so CMO3 combined adjacency matches the panel.
 */
internal fun PSD2LiveViewModel.moveParameterPanelNodeImpl(kind: String, id: String, parentGroupId: String?, beforeId: String?, beforeKind: String?) {
    applyRigStructure(
        "move",
        kind,
        id,
        kotlinx.serialization.json.buildJsonObject {
            put("parent_id", parentGroupId?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
            if (beforeId != null && beforeKind != null) {
                put("before_id", kotlinx.serialization.json.JsonPrimitive(beforeId))
                put("before_kind", kotlinx.serialization.json.JsonPrimitive(beforeKind))
            }
        },
    )
}

/** Links [horizontalId] + [partnerId] as a Cubism combined pair (2D pad), or unlinks them. */
internal fun PSD2LiveViewModel.setParameterLinkImpl(horizontalId: String, partnerId: String, linked: Boolean) {
    applyRigStructure(
        "link",
        "parameter",
        horizontalId,
        kotlinx.serialization.json.buildJsonObject {
            put("partner_id", kotlinx.serialization.json.JsonPrimitive(partnerId))
            put("linked", kotlinx.serialization.json.JsonPrimitive(linked))
        },
    )
}

internal fun PSD2LiveViewModel.withSavedChangesOrCancel(onCancel: () -> Unit, action: () -> Unit) = projectLifecycle.withSavedChangesOrCancel(onCancel, action)

/** Removes the armature as one undoable project change; a new one can be created afterwards. */
internal fun PSD2LiveViewModel.deleteSkeletonImpl(expectedState: String?, onComplete: (String?) -> Unit = {}) =
	editSkeleton("Delete skeleton", io.github.psd2live.application.WorkspaceDocumentOperation("skeleton_delete",
		kotlinx.serialization.json.JsonObject(emptyMap())), expectedState, onComplete)

internal fun PSD2LiveViewModel.editSkeleton(summary: String, operation: io.github.psd2live.application.WorkspaceDocumentOperation,
	expectedState: String?, onComplete: (String?) -> Unit) {
	if (expectedState == null) { onComplete("Project workspace unavailable"); return }
	val started = _state.value
	var committedState: String? = null
	saveWorkspaceEdit({ failure ->
		if (failure != null) updateState {
			if (it.projectId == started.projectId && it.projectOpenGeneration == started.projectOpenGeneration &&
				it.activeWorkspace.id == started.activeWorkspace.id) it.copy(statusText = failure) else it
		}
		// Entering Edit may reset the authored pose; its command must wait for this edit to finish.
		scope.launch {
			_state.first { !it.workspaceEditBusy }
			val confirmed = committedState
			val actual = currentWorkspaceState()
			val outcome = failure ?: if (confirmed != null && confirmed != actual)
				io.github.psd2live.application.WorkspaceConflict(confirmed, actual ?: "unloaded").message else null
			onComplete(outcome)
		}
	}) {
		val workspace: io.github.psd2live.application.WorkspaceDocumentPort = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
		committedState = workspace.applyDocumentEdits(expectedState, summary, listOf(operation), MutationAuthor.USER).state
	}
}

internal fun PSD2LiveViewModel.updateExportSetting(rebuild: Boolean = false, transform: (PSD2LiveState) -> PSD2LiveState) {
	updateState(transform)
	if (rebuild) schedulePreviewRebuild()
	editorChanged()
}

internal fun PSD2LiveViewModel.setDynamicsSubExpandedImpl(expanded: Boolean) {
	updateState { it.copy(dynamicsSubExpanded = expanded) }
}

internal fun PSD2LiveViewModel.setSimulationPresetsExpandedImpl(expanded: Boolean) {
	updateState { it.copy(simulationPresetsExpanded = expanded) }
}

internal fun PSD2LiveViewModel.setStrengthSubExpandedImpl(expanded: Boolean) {
	updateState { it.copy(strengthSubExpanded = expanded) }
}

/** Back to the default presets; hair simulations stay until their classic sway is restored. */
internal fun PSD2LiveViewModel.resetModelPresetsToDefaultImpl() {
    updateState { it.copy(strengthSubExpanded = false, dynamicsSubExpanded = false) }
    editPresetSettings(io.github.psd2live.application.WorkspaceSettingsIntent.presetDefaults())
}
