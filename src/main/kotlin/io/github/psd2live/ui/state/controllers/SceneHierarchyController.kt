/** Manages scene hierarchy selection, visibility, clipping masks, reparenting,
 * explicit delete modes, draw order, hit areas, colliders, and layer classification. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.application.CanvasAddress
import io.github.psd2live.application.CanvasViewMode
import io.github.psd2live.application.CanvasVisibility
import io.github.psd2live.application.CanvasVisibilityIntent
import io.github.psd2live.application.CanvasVisibilityProcessor
import io.github.psd2live.application.CanvasVisibilityScope
import io.github.psd2live.application.WorkspaceCanvasVisibilityPort
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceDrawOrderEdits
import io.github.psd2live.application.WorkspaceHierarchyEdits
import io.github.psd2live.application.WorkspaceHitAreaEdits
import io.github.psd2live.application.WorkspaceRigPort
import io.github.psd2live.application.WorkspaceSourcePort
import io.github.psd2live.core.RigHitAreas
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.RigStructureEdits
import io.github.psd2live.core.SeeThroughLayers
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.core.layerSelectionRange
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.RigDynamicSurface
import io.github.psd2live.document.RigHitArea
import io.github.psd2live.document.RigLogicGraphEdit
import io.github.psd2live.document.RigMeshCollider
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.RigDeformedGeometry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Scene hierarchy, selection, visibility, clipping masks, structure/reparenting, explicit delete modes
 * (deformer unwrap vs subtree, part ungroup vs subtree, multi-layer/object delete), draw order, hit areas,
 * and mesh colliders controller extracted from [PSD2LiveViewModel].
 */
internal class SceneHierarchyController(private val vm: PSD2LiveViewModel) {

	/** Last plain click. Shift-range stays anchored here until the next replace or toggle. */
	private var selectionAnchorId: String? = null
	private val pendingRigEdits = mutableMapOf<String, JsonObject>()

	var pendingSkeletonReparent by mutableStateOf<PSD2LiveViewModel.SkeletonReparent?>(null)
		private set

	/** Selected ArtMesh collider meshId in the unified Simulation Obstacles section. */
	var selectedMeshColliderId by mutableStateOf<String?>(null)

	fun noteSelectionAnchor(layerId: String?) {
		selectionAnchorId = layerId
	}

	fun clearSelectionAnchor() {
		selectionAnchorId = null
	}

	fun flushPendingRigEdit(token: String) {
		pendingRigEdits.remove(token)?.let(::recordStructure)
	}

	fun clearPendingRigEdits() {
		pendingRigEdits.clear()
	}

	// ---- Selection ----

	fun selectLayer(layerId: String?, additive: Boolean = false, subtractive: Boolean = false) {
		if (layerId != null && tryApplyClipMaskPick(layerId)) return
		vm.mutateState { current ->
			val previous = LinkedHashSet(current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) })
			val selected = when {
				layerId == null -> LinkedHashSet()
				subtractive -> LinkedHashSet(previous.filter { it != layerId })
				additive -> LinkedHashSet(previous).apply { add(layerId) }
				else -> LinkedHashSet<String>().apply { add(layerId) }
			}
			current.copy(
				selectedReferenceId = null,
				selectedLayerId = if (subtractive) current.selectedLayerId?.takeIf { it in selected }
					?: selected.lastOrNull() else layerId,
				selectedLayerIds = selected,
				selectedDeformerId = if (selected.isNotEmpty()) null else current.selectedDeformerId,
			)
		}
		when {
			layerId == null && !additive && !subtractive -> selectionAnchorId = null
			!additive && !subtractive -> selectionAnchorId = layerId
			additive && layerId != null -> selectionAnchorId = layerId
			subtractive && selectionAnchorId == layerId -> selectionAnchorId = vm._state.value.selectedLayerId
		}
	}

	fun selectLayers(layerIds: Collection<String>, additive: Boolean = false) {
		if (layerIds.isEmpty()) {
			if (!additive) selectLayer(null)
			return
		}
		vm.mutateState { current ->
			val selected = LinkedHashSet<String>()
			if (additive) selected += current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
			selected += layerIds
			current.copy(selectedReferenceId = null, selectedLayerId = layerIds.last(), selectedLayerIds = selected, selectedDeformerId = null)
		}
		selectionAnchorId = layerIds.last()
	}

	fun deselectLayers(layerIds: Collection<String>) {
		val removed = layerIds.toSet()
		if (removed.isEmpty()) return
		vm.mutateState { current ->
			val selected = LinkedHashSet(current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }.filter { it !in removed })
			current.copy(selectedLayerId = current.selectedLayerId?.takeIf { it in selected } ?: selected.lastOrNull(), selectedLayerIds = selected)
		}
		if (selectionAnchorId in removed) selectionAnchorId = vm._state.value.selectedLayerId
	}

	fun selectLayerRange(orderedLayerIds: List<String>, clickedId: String) {
		val anchor = selectionAnchorId ?: vm._state.value.selectedLayerId
		val range = layerSelectionRange(orderedLayerIds, anchor, clickedId)
		vm.mutateState { current ->
			current.copy(
				selectedLayerId = clickedId,
				selectedLayerIds = range.toCollection(LinkedHashSet()),
				selectedDeformerId = null,
			)
		}
	}

	fun toggleLayerSelection(layerId: String) {
		val selected = vm._state.value.selectedLayerIds.ifEmpty { setOfNotNull(vm._state.value.selectedLayerId) }
		if (layerId in selected) selectLayer(layerId, subtractive = true)
		else selectLayer(layerId, additive = true)
	}

	fun selectOnCanvas(workspaceId: String, canvasId: String, mode: CanvasMode, layerId: String?) {
		vm.updateCanvasPresentation(workspaceId, canvasId, mode) {
			it.copy(
				selectedLayerId = layerId,
				selectedLayerIds = setOfNotNull(layerId),
				selectedDeformerId = if (layerId != null) null else it.selectedDeformerId,
			)
		}
	}

	fun selectDeformer(deformerId: String?) {
		vm.mutateState {
			it.copy(
				selectedDeformerId = deformerId,
				selectedLayerId = if (deformerId != null) null else it.selectedLayerId,
				selectedLayerIds = if (deformerId != null) emptySet() else it.selectedLayerIds,
			)
		}
	}

	fun selectDrawables(drawableIds: List<String>) {
		val preview = vm._state.value.previewModel ?: return
		val layerIds = drawableIds.mapNotNull { id ->
			val isCopy = id in preview.rig.seeThroughCopies
			if (isCopy) id
			else preview.rig.ownLayerIdByDrawableId[id]
				?: id.takeIf { preview.rig.puppet.drawables.any { d -> d.id.raw == id } }
		}.distinct()
		if (layerIds.isEmpty()) return
		selectionAnchorId = layerIds.first()
		vm.mutateState { current ->
			current.copy(
				selectedLayerId = layerIds.first(),
				selectedLayerIds = layerIds.toCollection(LinkedHashSet()),
				selectedDeformerId = null,
			)
		}
	}

	fun setHoveredItem(layerId: String?, deformerId: String?) {
		val changed = vm.liveHoverChannel.update(layerId, deformerId)
		if (vm.compositorActiveCheck()) {
			if (changed) SkiaGpu.requestAllRedraws()
			val current = vm._state.value
			if (current.hoveredLayerId != null || current.hoveredDeformerId != null) {
				vm.mutateState {
					if (it.hoveredLayerId == null && it.hoveredDeformerId == null) it
					else it.copy(hoveredLayerId = null, hoveredDeformerId = null)
				}
			}
			return
		}
		vm.mutateState {
			if (it.hoveredLayerId == layerId && it.hoveredDeformerId == deformerId) it
			else it.copy(hoveredLayerId = layerId, hoveredDeformerId = deformerId)
		}
	}

	// ---- Clipping Masks ----

	fun beginClipMaskPick(sourceDrawableId: String) {
		val current = vm._state.value
		val valid = current.previewModel?.rig?.puppet?.drawables?.any { it.id.raw == sourceDrawableId } == true
		if (!valid) return
		vm.mutateState {
			it.copy(
				clipMaskPickSourceId = if (it.clipMaskPickSourceId == sourceDrawableId) null else sourceDrawableId,
				statusText = if (it.clipMaskPickSourceId == sourceDrawableId) tr("inspector.clipPickCancelled") else tr("inspector.clipPickPrompt"),
			)
		}
	}

	fun tryApplyClipMaskPick(layerId: String): Boolean {
		val current = vm._state.value
		val sourceId = current.clipMaskPickSourceId ?: return false
		val preview = current.previewModel ?: return false
		val pickedId = preview.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key ?: layerId
		val source = preview.rig.puppet.drawables.firstOrNull { it.id.raw == sourceId }
		val picked = preview.rig.puppet.drawables.firstOrNull { it.id.raw == pickedId }
		if (source == null) {
			vm.mutateState { it.copy(clipMaskPickSourceId = null) }
			return false
		}
		if (picked == null || picked.id == source.id) {
			vm.mutateState { it.copy(statusText = tr("inspector.clipPickInvalid")) }
			return true
		}
		val masks = (preview.rig.authoredMasksOf(source).maskedBy + picked.id).distinct()
		vm.mutateState { it.copy(clipMaskPickSourceId = null, statusText = tr("inspector.clipPickApplied", picked.name)) }
		applyRigStaticNow("mesh", sourceId, "masked_by" to JsonArray(masks.map { JsonPrimitive(it.raw) }))
		return true
	}

	private fun checkModifierBlocked(vararg ids: String?): Boolean {
		val preview = vm._state.value.previewModel ?: return false
		val ownership = HierarchyModifierOwnership.build(preview)
		for (id in ids) {
			if (id == null) continue
			val owner = ownership.ownerOfAny(id) ?: continue
			vm.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", owner.displayName))
			return true
		}
		return false
	}

	fun applyClipMask(
		targetDrawableIds: List<String>,
		maskDrawableId: String,
		replace: Boolean = false,
		invert: Boolean? = null,
	) {
		val preview = vm._state.value.previewModel ?: return
		if (checkModifierBlocked(maskDrawableId, *targetDrawableIds.toTypedArray())) return
		val drawables = preview.rig.puppet.drawables
		val byId = drawables.associateBy { it.id.raw }
		val mask = byId[maskDrawableId] ?: return
		val authoredById = drawables.associate { it.id.raw to preview.rig.authoredMasksOf(it) }

		fun wouldCycle(targetId: String, candidateMaskId: String): Boolean {
			if (targetId == candidateMaskId) return true
			val visited = HashSet<String>()
			val queue = ArrayDeque<String>()
			queue.add(candidateMaskId)
			while (queue.isNotEmpty()) {
				val cur = queue.removeFirst()
				if (!visited.add(cur)) continue
				for (m in authoredById[cur]?.maskedBy.orEmpty()) {
					if (m.raw == targetId) return true
					if (m.raw !in visited) queue.add(m.raw)
				}
			}
			return false
		}

		val edits = mutableListOf<JsonObject>()
		for (targetId in targetDrawableIds.distinct()) {
			val authored = authoredById[targetId] ?: continue
			if (wouldCycle(targetId, mask.id.raw)) continue
			val oldIds = authored.maskedBy.map { it.raw }
			val nextIds = if (replace) listOf(mask.id.raw) else (oldIds + mask.id.raw).distinct()
			val nextInvert = invert ?: authored.invertMask
			if (nextIds == oldIds && nextInvert == authored.invertMask) continue
			val fields = linkedMapOf<String, JsonElement>(
				"masked_by" to JsonArray(nextIds.map { JsonPrimitive(it) }),
			)
			if (nextInvert != authored.invertMask) fields["invert_mask"] = JsonPrimitive(nextInvert)
			edits += structureEdit("static", "mesh", targetId, JsonObject(fields))
		}
		recordStructures(edits)
	}

	fun removeClipMask(targetDrawableId: String, maskDrawableId: String) {
		val preview = vm._state.value.previewModel ?: return
		val target = preview.rig.puppet.drawables.firstOrNull { it.id.raw == targetDrawableId } ?: return
		val authored = preview.rig.authoredMasksOf(target)
		val oldIds = authored.maskedBy.map { it.raw }
		val nextIds = oldIds.filterNot { it == maskDrawableId }
		if (nextIds == oldIds) return
		val fields = linkedMapOf<String, JsonElement>(
			"masked_by" to JsonArray(nextIds.map { JsonPrimitive(it) }),
		)
		if (nextIds.isEmpty() && authored.invertMask) fields["invert_mask"] = JsonPrimitive(false)
		recordStructures(listOf(structureEdit("static", "mesh", targetDrawableId, JsonObject(fields))))
	}

	fun clearClipMasks(targetDrawableIds: List<String>) {
		val preview = vm._state.value.previewModel ?: return
		val byId = preview.rig.puppet.drawables.associateBy { it.id.raw }
		val edits = mutableListOf<JsonObject>()
		for (targetId in targetDrawableIds.distinct()) {
			val target = byId[targetId] ?: continue
			val authored = preview.rig.authoredMasksOf(target)
			if (authored.maskedBy.isEmpty() && !authored.invertMask) continue
			val fields = linkedMapOf<String, JsonElement>(
				"masked_by" to JsonArray(emptyList()),
				"invert_mask" to JsonPrimitive(false),
			)
			edits += structureEdit("static", "mesh", targetId, JsonObject(fields))
		}
		recordStructures(edits)
	}

	fun setInvertMask(targetDrawableIds: List<String>, invert: Boolean) {
		val preview = vm._state.value.previewModel ?: return
		val byId = preview.rig.puppet.drawables.associateBy { it.id.raw }
		val edits = mutableListOf<JsonObject>()
		for (targetId in targetDrawableIds.distinct()) {
			val target = byId[targetId] ?: continue
			val authored = preview.rig.authoredMasksOf(target)
			if (authored.maskedBy.isEmpty() || authored.invertMask == invert) continue
			edits += structureEdit("static", "mesh", targetId, JsonObject(linkedMapOf("invert_mask" to JsonPrimitive(invert))))
		}
		recordStructures(edits)
	}

	// ---- Visibility ----

	fun setDeformerVisibility(deformerId: String, visible: Boolean) =
		editCanvasVisibility(CanvasVisibilityIntent.Deformers(mapOf(deformerId to visible)))

	fun setDeformersVisibility(visibility: Map<String, Boolean>) {
		if (visibility.isEmpty()) return
		editCanvasVisibility(CanvasVisibilityIntent.Deformers(visibility))
	}

	fun toggleLayerVisibility(layerId: String) {
		setLayerVisibility(layerId, !vm._state.value.isLayerVisible(layerId))
	}

	fun setLayerVisibility(layerId: String, visible: Boolean) =
		editCanvasVisibility(CanvasVisibilityIntent.Layers(mapOf(layerId to visible)))

	fun setLayersVisibility(visibility: Map<String, Boolean>) {
		if (visibility.isEmpty()) return
		editCanvasVisibility(CanvasVisibilityIntent.Layers(visibility))
	}

	fun setAllLayersVisibility(visible: Boolean) {
		if (vm._state.value.analysis == null) return
		editCanvasVisibility(CanvasVisibilityIntent.AllLayers(visible))
	}

	fun invertLayerVisibility() {
		if (vm._state.value.analysis == null) return
		editCanvasVisibility(CanvasVisibilityIntent.InvertLayers)
	}

	fun isolateLayer(layerId: String) {
		if (vm._state.value.analysis == null) return
		editCanvasVisibility(CanvasVisibilityIntent.ToggleSolo(layerId))
	}

	fun editCanvasVisibility(intent: CanvasVisibilityIntent) {
		val current = vm._state.value
		val address = CanvasAddress(current.activeWorkspace.id, current.activeCanvas.id, current.activeCanvas.mode.canvasViewMode())
		val port: WorkspaceCanvasVisibilityPort? = vm.workspaceBackend
		val state = vm.currentWorkspaceState()
		if (port != null && state != null) {
			try {
				port.editCanvasVisibility(state, address, intent)
			} catch (failure: Exception) {
				vm.setErrorMessage(failure.message)
			}
			return
		}
		val scope = current.previewModel?.let { CanvasVisibilityScope.of(it, current.documentLayerVisibility) }
		val next = try {
			CanvasVisibilityProcessor.apply(CanvasPresentation.capture(current).canvasVisibility(), intent, scope)
		} catch (failure: IllegalArgumentException) {
			vm.setErrorMessage(failure.message)
			return
		}
		vm.mutateState {
			it.copy(
				layerVisibility = next.layers,
				deformerVisibility = next.deformers,
				isolatedLayerId = next.isolatedLayerId,
				isolationSnapshot = next.isolationSnapshot,
				statusText = tr("status.visibilityChanged"),
			)
		}
	}

	fun revealCanvasLayers(state: String?, workspaceId: String, canvasId: String, layerIds: Collection<String>): String? {
		val port: WorkspaceCanvasVisibilityPort = vm.workspaceBackend ?: return state
		if (state == null || layerIds.isEmpty()) return state
		val address = CanvasAddress(workspaceId, canvasId, CanvasMode.EDIT.canvasViewMode())
		return try {
			port.editCanvasVisibility(state, address, CanvasVisibilityIntent.Layers(layerIds.associateWith { true })).state
		} catch (_: IllegalStateException) {
			state
		} catch (_: IllegalArgumentException) {
			state
		}
	}

	fun applyCanvasVisibility(expected: PSD2LiveState, address: CanvasAddress, value: CanvasVisibility, changed: Boolean) =
		vm.withProjectStateLock {
			val current = vm._state.value
			check(current.projectId == expected.projectId && current.projectOpenGeneration == expected.projectOpenGeneration) {
				"Workspace changed while canvas visibility was being prepared"
			}
			val mode = if (address.mode == CanvasViewMode.EDIT) CanvasMode.EDIT else CanvasMode.PREVIEW
			vm.updateCanvasPresentation(address.workspaceId, address.canvasId, mode) {
				it.copy(
					layerVisibility = value.layers,
					deformerVisibility = value.deformers,
					isolatedLayerId = value.isolatedLayerId,
					isolationSnapshot = value.isolationSnapshot,
				)
			}
			if (changed) vm.mutateState {
				it.copy(
					statusText = tr("status.visibilityChanged"),
					projectDirty = it.projectDirty || it.analysis != null,
					projectEditVersion = it.projectEditVersion + 1,
					projectAuxiliaryVersion = it.projectAuxiliaryVersion + 1,
				)
			}
		}

	// ---- Rig Structure, Delete Modes & Reparenting ----

	fun applyRigStaticLive(token: String, kind: String, id: String, vararg fields: Pair<String, JsonElement>) {
		val edit = structureEdit("static", kind, id, JsonObject(linkedMapOf(*fields)))
		vm.beginEditorSessionInternal(token)
		pendingRigEdits[token] = edit
		patchPreview(edit)
	}

	fun applyRigStaticNow(kind: String, id: String, vararg fields: Pair<String, JsonElement>) {
		recordStructure(structureEdit("static", kind, id, JsonObject(linkedMapOf(*fields))))
	}

	fun applyRigStructureLive(token: String, action: String, kind: String, id: String, fields: JsonObject) {
		val edit = structureEdit(action, kind, id, fields)
		vm.beginEditorSessionInternal(token)
		pendingRigEdits[token] = edit
		patchPreview(edit)
	}

	private fun patchPreview(edit: JsonObject) {
		val current = vm._state.value.previewModel ?: return
		val patched = runCatching { RigStructureEdits.apply(current.rig.puppet, listOf(edit)) }.getOrNull()
			?.let { SeeThroughLayers.refresh(it, current) } ?: return
		vm.mutateState {
			it.copy(
				previewModel = it.previewModel?.copy(rig = it.previewModel.rig.copy(puppet = patched)) ?: current,
				previewModelDirty = true,
				projectDirty = true,
			)
		}
	}

	internal fun structureEdit(action: String, kind: String, id: String, fields: JsonObject) =
		JsonObject(
			linkedMapOf(
				"action" to JsonPrimitive(action),
				"kind" to JsonPrimitive(kind),
				"id" to JsonPrimitive(id),
			) + fields,
		)

	fun applyRigStructure(action: String, kind: String, id: String, fields: JsonObject = JsonObject(emptyMap())) {
		recordStructure(structureEdit(action, kind, id, fields))
	}

	/**
	 * Deletes deformers innermost-first.
	 * - [deleteSubtree] = false: unwrap mode ("Delete deformer only (keep children)"), baking children safely into parent.
	 * - [deleteSubtree] = true: subtree mode ("Delete entire subtree"), recursively deleting descendant deformers and child layers atomically.
	 */
	fun deleteDeformers(idsInnermostFirst: List<String>, deleteSubtree: Boolean = false) {
		if (idsInnermostFirst.isEmpty()) return
		if (checkModifierBlocked(*idsInnermostFirst.toTypedArray())) return
		val preview = vm._state.value.previewModel ?: return
		val puppet = preview.rig.puppet
		val byId = puppet.deformers.associateBy { it.id.raw }
		val overrides = vm._state.value.hierarchyParentOverrides

		if (!deleteSubtree) {
			val edits = idsInnermostFirst.mapNotNull { id ->
				val d = byId[id] ?: return@mapNotNull null
				val kind = if (d is Deformer.Warp) "warp" else "rotation"
				structureEdit("delete", kind, id, JsonObject(emptyMap()))
			}
			if (edits.isEmpty()) return
			val removed = idsInnermostFirst.toSet()
			vm.mutateState { current ->
				current.copy(selectedDeformerId = if (current.selectedDeformerId in removed) null else current.selectedDeformerId)
			}
			recordStructures(edits)
			return
		}

		// Subtree delete: route through SceneDeleteTarget.Deformer(DELETE_SUBTREE) so CMO3/copied meshes are deleted cleanly.
		val deformerIds = LinkedHashSet<String>()
		fun collectDeformers(id: String) {
			if (id !in byId) return
			for (child in puppet.deformers) {
				val parent = overrides[child.id.raw] ?: child.parent?.raw
				if (parent == id && child.id.raw !in deformerIds) collectDeformers(child.id.raw)
			}
			deformerIds += id
		}
		idsInnermostFirst.forEach(::collectDeformers)
		val descendantLayers = LinkedHashSet<String>()
		for (drawable in puppet.drawables) {
			val parent = overrides[drawable.id.raw] ?: drawable.parentDeformerId?.raw
			if (parent != null && parent in deformerIds) {
				descendantLayers += drawable.id.raw
				preview.rig.ownLayerIdByDrawableId[drawable.id.raw]?.let { descendantLayers += it }
			}
		}
		val structEdits = idsInnermostFirst.mapNotNull { id ->
			val d = byId[id] ?: return@mapNotNull null
			val kind = if (d is Deformer.Warp) "warp" else "rotation"
			structureEdit("delete", kind, id, buildJsonObject { put("mode", JsonPrimitive("delete_subtree")) })
		}
		if (structEdits.isEmpty()) return
		val operations = listOf(
			WorkspaceDocumentOperation("rig_edit_structure", buildJsonObject { put("edits", JsonArray(structEdits)) }),
		)
		val workspace = vm.workspaceBackend
		if (workspace == null) {
			deleteDeformers(deformerIds.toList(), deleteSubtree = false)
			return
		}
		val port: WorkspaceDocumentPort = workspace
		val summary = tr("canvas.hierarchy.deleteDeformerSubtreeSummary", deformerIds.size + descendantLayers.size)
		vm.runWorkspaceCommand(
			after = {
				vm.mutateState { cur ->
					cur.copy(
						selectedDeformerId = if (cur.selectedDeformerId in deformerIds) null else cur.selectedDeformerId,
						selectedLayerIds = cur.selectedLayerIds - descendantLayers,
						selectedLayerId = cur.selectedLayerId?.takeUnless { it in descendantLayers },
						statusText = summary,
					)
				}
			},
		) { state ->
			port.applyDocumentEdits(state, summary, operations, MutationAuthor.USER)
		}
	}

	/**
	 * Explicit Part deletion:
	 * - [deleteSubtree] = false: "Ungroup (keep children)" — promotes children to the parent part and deletes the Part itself.
	 * - [deleteSubtree] = true: "Delete entire subtree" — recursively deletes the Part and all descendant parts, deformers & meshes.
	 */
	fun deletePart(partId: String, deleteSubtree: Boolean) {
		val preview = vm._state.value.previewModel ?: return
		val puppet = preview.rig.puppet
		val partById = puppet.parts.associateBy { it.id.raw }
		if (partId !in partById) return
		val partIds = LinkedHashSet<String>()
		val partDrawableIds = LinkedHashSet<String>()
		fun collectParts(id: String) {
			if (!partIds.add(id)) return
			val part = partById[id] ?: return
			for (child in part.children) {
				when (child) {
					is OrgChild.Part -> collectParts(child.id.raw)
					is OrgChild.Drawable -> partDrawableIds += child.id.raw
				}
			}
		}
		collectParts(partId)
		val partDeformers = puppet.deformers.filter { it.partId?.raw in partIds }.mapTo(LinkedHashSet()) { it.id.raw }
		val removedLayers = LinkedHashSet<String>(partDrawableIds).apply {
			partDrawableIds.mapNotNullTo(this) { preview.rig.ownLayerIdByDrawableId[it] }
		}
		val mode = if (deleteSubtree) "delete_subtree" else "ungroup_keep_children"
		val deleteEdit = structureEdit("delete", "part", partId, buildJsonObject { put("mode", JsonPrimitive(mode)) })
		val operations = listOf(
			WorkspaceDocumentOperation("rig_edit_structure", buildJsonObject { put("edits", JsonArray(listOf(deleteEdit))) }),
		)
		val workspace = vm.workspaceBackend ?: run {
			recordStructure(deleteEdit)
			return
		}
		val port: WorkspaceDocumentPort = workspace
		val summary = if (deleteSubtree) {
			tr("canvas.hierarchy.deletePartSubtreeSummary", partDrawableIds.size + partDeformers.size + partIds.size)
		} else {
			tr("canvas.hierarchy.ungroupPartSummary")
		}
		vm.runWorkspaceCommand(
			after = {
				vm.mutateState { cur ->
					cur.copy(
						selectedDeformerId = if (deleteSubtree && cur.selectedDeformerId in partDeformers) null else cur.selectedDeformerId,
						selectedLayerIds = if (deleteSubtree) cur.selectedLayerIds - removedLayers else cur.selectedLayerIds,
						selectedLayerId = if (deleteSubtree && cur.selectedLayerId in removedLayers) null else cur.selectedLayerId,
						statusText = summary,
					)
				}
			},
		) { state ->
			port.applyDocumentEdits(state, summary, operations, MutationAuthor.USER)
		}
	}

	/** Returns true when deformer [deformerId] has at least one child deformer or child drawable. */
	fun deformerHasChildren(deformerId: String): Boolean {
		val preview = vm._state.value.previewModel ?: return false
		val overrides = vm._state.value.hierarchyParentOverrides
		val puppet = preview.rig.puppet
		if (puppet.deformers.any { (overrides[it.id.raw] ?: it.parent?.raw) == deformerId }) return true
		return puppet.drawables.any { (overrides[it.id.raw] ?: it.parentDeformerId?.raw) == deformerId }
	}

	/** Deletes the active selection in Object/SELECT/DEFORM mode or the hierarchy tree (references, deformers, or layers). */
	fun deleteSelectedObjects(): Boolean {
		val current = vm._state.value
		current.selectedReferenceId?.let { refId ->
			vm.removeReference(refId)
			return true
		}
		current.selectedDeformerId?.let { deformerId ->
			deleteDeformers(listOf(deformerId), deleteSubtree = false)
			return true
		}
		val layerIds = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }.toList()
		if (layerIds.isEmpty()) return false
		deleteLayers(layerIds)
		return true
	}

	fun deleteLayers(layerIds: Collection<String>) {
		val unique = layerIds.distinct()
		if (unique.isEmpty()) return
		if (unique.size == 1) {
			deleteLayer(unique.single())
			return
		}
		val workspace = vm.workspaceBackend
		if (workspace != null) {
			val port: WorkspaceDocumentPort = workspace
			val ops = unique.map { id ->
				WorkspaceDocumentOperation("layer_delete", buildJsonObject { put("layer_id", JsonPrimitive(id)) })
			}
			val summary = tr("status.layersDeleted", unique.size)
			vm.runWorkspaceCommand(
				after = {
					vm.mutateState { cur ->
						cur.copy(
							selectedLayerIds = cur.selectedLayerIds - unique.toSet(),
							selectedLayerId = cur.selectedLayerId?.takeUnless { it in unique },
							statusText = summary,
						)
					}
				},
			) { state ->
				port.applyDocumentEdits(state, summary, ops, MutationAuthor.USER)
			}
			return
		}
		unique.forEach(::deleteLayer)
	}

	fun deleteLayer(layerId: String) {
		if (vm.workspaceBackend != null) {
			val port: WorkspaceSourcePort = requireNotNull(vm.workspaceBackend)
			vm.runWorkspaceCommand { state -> port.deleteLayer(layerId, state) }
			return
		}
		val analysis = vm._state.value.analysis
		val layerName = analysis?.layers?.firstOrNull { it.source.id.raw == layerId }?.source?.name ?: layerId
		vm.mutateState { current ->
			current.copy(
				selectedLayerId = if (current.selectedLayerId == layerId) null else current.selectedLayerId,
				selectedLayerIds = current.selectedLayerIds - layerId,
				statusText = tr("status.layerDeleted", layerName),
			)
		}
		vm.schedulePreviewRebuildInternal()
		vm.editorChangedInternal()
	}

	private fun recordStructure(edit: JsonObject) = recordStructures(listOf(edit))

	private fun recordStructures(edits: List<JsonObject>) {
		if (edits.isEmpty()) return
		val expected = vm.currentWorkspaceState() ?: return
		val command = JsonObject(
			linkedMapOf(
				"op" to JsonPrimitive("structure"),
				"edits" to JsonArray(edits),
			),
		)
		vm.saveAuthoringEdits(expected, JsonArray(listOf(command))) {}
	}

	fun resolveSkeletonReparent(apply: Boolean) {
		val change = pendingSkeletonReparent ?: return
		pendingSkeletonReparent = null
		if (apply && change.state == vm.currentWorkspaceState()) commitReparent(change.child, change.parent)
	}

	fun reparentItem(childId: String, newParentId: String?) {
		val rig = vm._state.value.previewModel?.rig ?: return
		if (checkModifierBlocked(childId, newParentId)) return
		if (rig.skeletonBinding?.meshes?.containsKey(childId) == true ||
			rig.skeletonBinding?.bones?.any { it.deformer?.raw == childId } == true
		) {
			pendingSkeletonReparent = PSD2LiveViewModel.SkeletonReparent(childId, newParentId, vm.currentWorkspaceState() ?: return)
		} else {
			commitReparent(childId, newParentId)
		}
	}

	private fun commitReparent(childId: String, newParentId: String?) {
		val puppet = vm._state.value.previewModel?.rig?.puppet ?: return
		val edit = try {
			WorkspaceHierarchyEdits.reparent(puppet, childId, newParentId)
		} catch (failure: IllegalArgumentException) {
			vm.setErrorMessage(failure.message)
			return
		}
		if (edit == null) return
		val port: WorkspaceRigPort = vm.workspaceBackend ?: return
		vm.runWorkspaceCommand(after = { vm.mutateState { it.copy(statusText = tr("status.hierarchyUpdated")) } }) { state ->
			port.authorRig(state, WorkspaceHierarchyEdits.journal(edit), MutationAuthor.USER)
		}
	}

	// ---- Draw Order, Hit Areas, Touch Policy, Colliders, Dynamic Surfaces, Logic Graph, Classification ----

	fun setLayerDrawOrder(targetId: String, order: Float) = changeLayerDrawOrder(targetId, order)
	fun resetLayerDrawOrder(targetId: String) = changeLayerDrawOrder(targetId, null)

	private fun changeLayerDrawOrder(targetId: String, order: Float?) {
		if (checkModifierBlocked(targetId)) return
		val request = WorkspaceDrawOrderEdits.request(targetId, order)
		vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen }?.let { workspace ->
			val port: WorkspaceDocumentPort = workspace
			vm.runWorkspaceCommand { state ->
				port.applyDocumentEdits(state, "Updated drawing order", listOf(WorkspaceDocumentOperation(WorkspaceDrawOrderEdits.OP, request)), MutationAuthor.USER)
			}
			return
		}
		val current = vm._state.value
		val model = current.previewModel ?: return
		val candidate = try {
			WorkspaceDrawOrderEdits.apply(WorkspaceStateCodec.document(current), model, request)
		} catch (failure: Exception) {
			vm.setErrorMessage(failure.message ?: "Invalid drawing order")
			return
		}
		val orders = candidate.settings.getValue("drawOrderOverrides").jsonObject.mapValues { it.value.jsonPrimitive.float }
		if (orders == current.drawOrderOverrides) return
		vm.mutateState { it.copy(drawOrderOverrides = orders, projectDirty = true) }
		vm.editorChangedInternal("Updated drawing order")
	}

	private fun editHitAreas(operations: List<WorkspaceDocumentOperation>) {
		if (operations.isEmpty()) return
		vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen }?.let { workspace ->
			val port: WorkspaceDocumentPort = workspace
			vm.runWorkspaceCommand { state -> port.applyDocumentEdits(state, "Updated hit areas", operations, MutationAuthor.USER) }
			return
		}
		val current = vm._state.value
		val model = current.previewModel ?: return
		val candidate = try {
			operations.fold(WorkspaceStateCodec.document(current)) { document, operation ->
				WorkspaceHitAreaEdits.apply(operation, document, model)
			}
		} catch (failure: Exception) {
			vm.setErrorMessage(failure.message ?: "Invalid hit area")
			return
		}
		if (candidate.rigEdits.hitAreas == current.rigEdits.hitAreas) return
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(hitAreas = candidate.rigEdits.hitAreas), projectDirty = true) }
		vm.editorChangedInternal("Updated hit areas")
	}

	private fun hitAreaOp(operation: String, request: JsonObject) = WorkspaceDocumentOperation(operation, request)

	fun assignMeshHitArea(meshId: String, areaId: String?) {
		val edits = WorkspaceHitAreaEdits
		editHitAreas(
			vm._state.value.rigEdits.hitAreas.mapNotNull { area ->
				val member = meshId in area.meshes
				when {
					area.id == areaId && !member -> hitAreaOp(edits.PUT, edits.put(area.id, meshes = area.meshes + meshId))
					area.id != areaId && member && area.meshes.size == 1 -> hitAreaOp(edits.DELETE, edits.delete(area.id))
					area.id != areaId && member -> hitAreaOp(edits.PUT, edits.put(area.id, meshes = area.meshes - meshId))
					else -> null
				}
			},
		)
	}

	fun toggleMeshHitArea(meshId: String, areaId: String) {
		val edits = WorkspaceHitAreaEdits
		val area = vm._state.value.rigEdits.hitAreas.firstOrNull { it.id == areaId } ?: return
		editHitAreas(
			listOf(
				when {
					meshId !in area.meshes -> hitAreaOp(edits.PUT, edits.put(area.id, meshes = area.meshes + meshId))
					area.meshes.size == 1 -> hitAreaOp(edits.DELETE, edits.delete(area.id))
					else -> hitAreaOp(edits.PUT, edits.put(area.id, meshes = area.meshes - meshId))
				},
			),
		)
	}

	fun createHitArea(meshIds: List<String>) {
		if (meshIds.isEmpty()) return
		val edits = WorkspaceHitAreaEdits
		editHitAreas(listOf(hitAreaOp(edits.PUT, edits.put(RigHitAreas.nextId(vm._state.value.rigEdits.hitAreas), meshes = meshIds))))
	}

	fun renameHitArea(id: String, name: String) {
		val trimmed = name.trim()
		val area = vm._state.value.rigEdits.hitAreas.firstOrNull { it.id == id } ?: return
		if (trimmed.isEmpty() || trimmed == area.name) return
		editHitAreas(listOf(hitAreaOp(WorkspaceHitAreaEdits.PUT, WorkspaceHitAreaEdits.put(id, name = trimmed))))
	}

	fun changeHitAreaId(id: String, newId: String) {
		val trimmed = newId.trim()
		if (trimmed == id || vm._state.value.rigEdits.hitAreas.none { it.id == id }) return
		if (!RigHitAreas.ID.matches(trimmed)) {
			vm.setErrorMessage(tr("hitArea.invalidId"))
			return
		}
		editHitAreas(listOf(hitAreaOp(WorkspaceHitAreaEdits.PUT, WorkspaceHitAreaEdits.put(id, newId = trimmed))))
	}

	fun deleteHitArea(id: String) =
		editHitAreas(listOf(hitAreaOp(WorkspaceHitAreaEdits.DELETE, WorkspaceHitAreaEdits.delete(id))))

	fun presetHitAreas() =
		editHitAreas(listOf(hitAreaOp(WorkspaceHitAreaEdits.PRESET, JsonObject(emptyMap()))))

	fun setMeshTouchPolicy(meshId: String, policy: Int?) {
		val current = vm._state.value.rigEdits.touchPolicies
		val next = if (policy == null) current - meshId else current + (meshId to policy)
		if (next == current) return
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(touchPolicies = next), projectDirty = true) }
		vm.editorChangedInternal("Updated touch policy")
	}

	fun toggleMeshCollider(meshId: String, enabled: Boolean, friction: Float = 0.2f, margin: Float = 1.0f) {
		val current = vm._state.value.rigEdits.meshColliders
		val next = if (enabled) {
			if (current.any { it.meshId == meshId }) current else current + RigMeshCollider(meshId, friction, margin)
		} else {
			current.filterNot { it.meshId == meshId }
		}
		if (next == current) return
		if (enabled) selectedMeshColliderId = meshId
		else if (selectedMeshColliderId == meshId) selectedMeshColliderId = next.firstOrNull()?.meshId
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(meshColliders = next), projectDirty = true) }
		vm.editorChangedInternal("Updated mesh collider")
	}

	fun updateMeshCollider(collider: RigMeshCollider) {
		val current = vm._state.value.rigEdits.meshColliders
		val idx = current.indexOfFirst { it.meshId == collider.meshId }
		val next = if (idx >= 0) current.mapIndexed { i, c -> if (i == idx) collider else c } else current + collider
		if (next == current) return
		selectedMeshColliderId = collider.meshId
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(meshColliders = next), projectDirty = true) }
		vm.editorChangedInternal("Updated mesh collider")
	}

	fun removeMeshCollider(meshId: String) = toggleMeshCollider(meshId, enabled = false)

	fun openSimulationCollider(meshId: String) {
		selectedMeshColliderId = meshId
		vm.setModuleVisible("simulation", true)
		vm.requestSelectDockModule("simulation")
	}

	fun toggleDynamicSurface(meshId: String, enabled: Boolean) {
		val current = vm._state.value.rigEdits.dynamicSurfaces
		val next = if (enabled) {
			if (current.any { it.meshId == meshId }) current
			else current + RigDynamicSurface(id = "surface_${current.size + 1}", meshId = meshId)
		} else {
			current.filterNot { it.meshId == meshId }
		}
		if (next == current) return
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(dynamicSurfaces = next), projectDirty = true) }
		vm.editorChangedInternal("Updated dynamic surface")
	}

	fun updateDynamicSurface(surface: RigDynamicSurface) {
		val current = vm._state.value.rigEdits.dynamicSurfaces
		val idx = current.indexOfFirst { it.meshId == surface.meshId }
		if (idx < 0 || current[idx] == surface) return
		val next = current.mapIndexed { i, s -> if (i == idx) surface else s }
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(dynamicSurfaces = next), projectDirty = true) }
		vm.editorChangedInternal("Updated dynamic surface")
	}

	fun openLogicGraph() {
		vm.setModuleVisible("logicGraph", true)
		vm.requestSelectDockModule("logicGraph")
	}

	fun updateLogicGraph(edit: RigLogicGraphEdit?) {
		val normalized = edit?.takeIf { !it.isEmpty }
		if (normalized == vm._state.value.rigEdits.logicGraph) return
		vm.mutateState { it.copy(rigEdits = it.rigEdits.copy(logicGraph = normalized), projectDirty = true) }
		vm.editorChangedInternal("Updated logic graph")
	}

	fun previewHitTest(model: RigPreviewModel, geometry: RigDeformedGeometry, worldX: Float, worldY: Float): RigHitArea? {
		val areas = vm._state.value.rigEdits.hitAreas
		if (areas.isEmpty()) return null
		val hit = RigHitAreas.areaAt(areas, model.rig.puppet, geometry, worldX, worldY)
		if (hit != null) vm.addLog(tr("log.hitArea.hit", hit.name, hit.id), tag = "HitArea")
		else vm.addLog(tr("log.hitArea.miss"), tag = "HitArea")
		return hit
	}

	fun setLayerClassification(layerId: String, override: LayerClassificationOverride) {
		vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen }?.let { workspace ->
			val port: WorkspaceSourcePort = workspace
			vm.runWorkspaceCommand { state ->
				port.classifyLayer(
					layerId,
					buildJsonObject {
						put("type", override.type.name)
						put("role", override.tag.name)
						put("side", override.side.name)
						put("parameter", override.parameter)
						put("switch_id", override.switchId)
					},
					state,
				)
			}
			return
		}
		vm.mutateState {
			it.copy(
				layerOverrides = it.layerOverrides + (layerId to override),
				statusText = tr("status.classificationChanged"),
			)
		}
		vm.schedulePreviewRebuildInternal()
		vm.editorChangedInternal()
	}
}
