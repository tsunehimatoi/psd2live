/** Controller for object/asset clipboard operations, mesh duplication, find/replace, and ID conversion. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceObjectEdits
import io.github.psd2live.core.RigIdConversion
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.CrossProjectClipboard
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.util.runBestEffort
import io.github.psd2live.util.runQuietly
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Unified object & asset clipboard (Copy / Cut / Paste), mesh duplication, find & replace, and ID conversion
 * controller extracted from [PSD2LiveViewModel].
 *
 * Awaits cross-project clipboard IO before cut/paste (preventing race conditions) and supports
 * ArtMesh, Warp/Rotation deformers, Parts, CanvasLayers, References, Assets/Folders, and Parameters.
 */
internal class ClipboardController(private val vm: PSD2LiveViewModel) {

	var objectClipboard by mutableStateOf<List<String>>(emptyList())
		private set

	var objectDialog by mutableStateOf<PSD2LiveViewModel.ObjectDialog?>(null)
		private set

	/** True when the last clipboard capture came from a Cut operation (originals deleted, paste from snapshot). */
	private var cutSnapshotActive: Boolean = false

	/** Tracks any in-flight clipboard write so subsequent Cut/Paste always awaits completion first. */
	@Volatile
	private var pendingClipboardWrite: Job? = null

	/** Lightweight asset/folder clipboard for MaterialsPanel Ctrl+C / Ctrl+X / Ctrl+V operations. */
	private var assetClipboardIds: List<String> = emptyList()
	private var assetClipboardCut: Boolean = false

	fun openObjectDialog(dialog: PSD2LiveViewModel.ObjectDialog) {
		if (vm._state.value.previewModel != null) objectDialog = dialog
	}

	fun dismissObjectDialog() {
		objectDialog = null
	}

	fun selectedObjectTargets(): List<String> {
		val current = vm._state.value
		val preview = current.previewModel ?: return emptyList()
		val targets = ArrayList<String>()
		val layers = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
		val matchedLayerIds = HashSet<String>()
		val ownership = HierarchyModifierOwnership.build(preview)
		for (d in preview.rig.puppet.drawables) {
			if (d.id.raw in preview.rig.seeThroughCopies) continue
			if (ownership.isModifierGeneratedMesh(d.id.raw) && d.id.raw !in layers) continue
			val ownLayer = preview.rig.ownLayerIdByDrawableId[d.id.raw]
			if (d.mesh != null && (d.id.raw in layers || ownLayer in layers)) {
				targets += "mesh:${d.id.raw}"
				if (ownLayer != null) matchedLayerIds += ownLayer
				matchedLayerIds += d.id.raw
			}
		}
		for (layerId in layers) {
			if (layerId !in matchedLayerIds && current.analysis?.source?.layers?.any { it.id.raw == layerId } == true) {
				targets += "layer:$layerId"
			}
		}
		current.selectedDeformerId?.let { id ->
			preview.rig.puppet.deformers.firstOrNull { it.id.raw == id }?.let { def ->
				targets += "${if (def is Deformer.Warp) "warp" else "rotation"}:${def.id.raw}"
			}
		}
		current.selectedReferenceId?.let { refId ->
			if (current.scene.references.any { it.id == refId }) {
				targets += "reference:$refId"
			}
		}
		current.selectedPartId?.let { partId ->
			if (preview.rig.puppet.parts.any { it.id.raw == partId }) {
				targets += "part:$partId"
			}
		}
		current.selectedParameterId?.let { paramId ->
			if (preview.rig.puppet.parameters.any { it.id.raw == paramId }) {
				targets += "parameter:$paramId"
			}
		}
		for (layerId in layers) {
			if (layerId !in matchedLayerIds) {
				if (preview.rig.puppet.parts.any { it.id.raw == layerId }) targets += "part:$layerId"
				else if (preview.rig.puppet.parameters.any { it.id.raw == layerId }) targets += "parameter:$layerId"
			}
		}
		return targets.distinct()
	}

	fun hasObjectClipboard(): Boolean =
		objectClipboard.isNotEmpty() || assetClipboardIds.isNotEmpty() || pendingClipboardWrite?.isActive == true ||
			CrossProjectClipboard.shared.latestObjectMeta() != null

	private fun modifierOwnerIn(targets: List<String>, parent: String? = null): ModifierObjectOwner? {
		val preview = vm._state.value.previewModel ?: return null
		val ownership = HierarchyModifierOwnership.build(preview)
		for (ref in targets) {
			val kind = ref.substringBefore(':')
			val id = ref.substringAfter(':', "")
			if (id.isEmpty()) continue
			val owner = when (kind) {
				"warp", "rotation" -> ownership.ownerOfDeformer(id)
				"mesh" -> ownership.ownerOfMesh(id)
				else -> null
			}
			if (owner != null) return owner
		}
		if (parent != null) {
			val pKind = parent.substringBefore(':')
			val pId = parent.substringAfter(':', "")
			if (pId.isNotEmpty() && (pKind == "warp" || pKind == "rotation")) {
				ownership.ownerOfDeformer(pId)?.let { return it }
			}
		}
		return null
	}

	fun copyObjects(targets: List<String> = selectedObjectTargets()): Boolean {
		if (targets.isEmpty()) {
			vm.setErrorMessage(tr("objectOps.nothingSelected"))
			return false
		}
		modifierOwnerIn(targets)?.let { owner ->
			vm.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", owner.displayName))
			return false
		}
		val unique = targets.distinct()
		objectClipboard = unique
		cutSnapshotActive = false
		assetClipboardIds = emptyList()
		assetClipboardCut = false
		vm.mutateState { it.copy(statusText = tr("objectOps.copied", objectClipboard.size)) }
		val workspace = vm.workspaceBackend as? DesktopWorkspace
		if (workspace != null) {
			val prev = pendingClipboardWrite
			pendingClipboardWrite = vm.scope.launch(Dispatchers.IO) {
				runQuietly { prev?.join() }
				runBestEffort("ClipboardController.copyObjects") { workspace.copyObjectsToCrossProjectClipboard(unique) }
			}
		}
		return true
	}

	/** Copies asset/folder IDs from the Materials panel via UnifiedClipboardEngine + CrossProjectClipboard. */
	fun copyAssets(ids: List<String>): Boolean {
		val pool = vm._state.value.assets
		val targets = ids.distinct().mapNotNull { id ->
			when {
				pool.asset(id) != null -> "asset:$id"
				pool.folder(id) != null -> "folder:$id"
				else -> null
			}
		}
		if (targets.isEmpty()) return false
		if (!copyObjects(targets)) return false
		assetClipboardIds = targets.map { it.substringAfter(':') }
		assetClipboardCut = false
		return true
	}

	/** Cuts asset/folder IDs in the Materials panel via UnifiedClipboardEngine + CrossProjectClipboard. */
	fun cutAssets(ids: List<String>): Boolean {
		val pool = vm._state.value.assets
		val targets = ids.distinct().mapNotNull { id ->
			val asset = pool.asset(id)
			val folder = pool.folder(id)
			when {
				asset != null && !asset.isReadOnly -> "asset:$id"
				folder != null && !folder.systemReadOnly -> "folder:$id"
				else -> null
			}
		}
		if (targets.isEmpty()) return false
		val workspace = (vm.workspaceBackend as? DesktopWorkspace)?.takeUnless { vm.editorSessions.anyOpen }
		if (workspace != null) {
			assetClipboardIds = emptyList()
			assetClipboardCut = false
			return cutObjects(targets)
		}
		assetClipboardIds = targets.map { it.substringAfter(':') }
		assetClipboardCut = true
		vm.setStatusText(tr("objectOps.cutDone", targets.size))
		return true
	}

	/** Pastes copied or cut assets/folders (same-project or cross-project) into [targetFolderId] in the Materials panel. */
	fun pasteAssets(targetFolderId: String?): Boolean {
		val workspace = (vm.workspaceBackend as? DesktopWorkspace)?.takeUnless { vm.editorSessions.anyOpen }
		val hasCrossProject = CrossProjectClipboard.shared.latestObjectMeta() != null || pendingClipboardWrite?.isActive == true
		if (workspace != null && hasCrossProject) {
			val waitJob = pendingClipboardWrite
			val targetParent = targetFolderId?.let { "folder:$it" }
			vm.scope.launch {
				try {
					waitJob?.join()
					val outcome = workspace.pasteObjectsFromCrossProjectClipboard(targetParent, tr("objectOps.pastedCrossProject", 1))
					val status = if (outcome.createdParameterCount > 0) {
						tr("objectOps.pastedCrossProjectWithParams", outcome.pastedCount, outcome.createdParameterCount)
					} else {
						tr("objectOps.pastedCrossProject", outcome.pastedCount)
					}
					assetClipboardIds = emptyList()
					assetClipboardCut = false
					vm.mutateState { it.copy(statusText = status) }
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (failure: Exception) {
					vm.setErrorMessage(failure.message ?: failure.javaClass.simpleName)
				}
			}
			return true
		}
		val ids = assetClipboardIds
		if (ids.isEmpty()) return false
		val library = vm._state.value.assets
		val valid = ids.filter { library.asset(it) != null || library.folder(it) != null }
		if (valid.isEmpty()) return false
		if (assetClipboardCut) {
			vm.moveMaterials(valid, targetFolderId)
			assetClipboardIds = emptyList()
			assetClipboardCut = false
			return true
		}
		val firstAsset = valid.firstOrNull { library.asset(it) != null }
		if (firstAsset != null) {
			vm.placeMaterial(firstAsset, reference = false)
			return true
		}
		return false
	}

	/**
	 * Cuts [targets] through the unified [io.github.psd2live.core.clipboard.UnifiedClipboardEngine] in one atomic,
	 * undoable edit covering all 8 object types (ArtMesh, Warp/Rotation deformer, Part, CanvasLayer, Reference,
	 * Asset/Folder, Parameter).
	 */
	fun cutObjects(targets: List<String> = selectedObjectTargets()): Boolean {
		if (targets.isEmpty()) {
			vm.setErrorMessage(tr("objectOps.nothingSelected"))
			return false
		}
		modifierOwnerIn(targets)?.let { owner ->
			vm.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", owner.displayName))
			return false
		}
		val workspace = (vm.workspaceBackend as? DesktopWorkspace)?.takeUnless { vm.editorSessions.anyOpen } ?: return false
		val unique = targets.distinct()
		val removedDeformers = unique.mapNotNullTo(HashSet()) {
			val kind = it.substringBefore(':')
			if (kind == "warp" || kind == "rotation") it.substringAfter(':') else null
		}
		val removedRefs = unique.mapNotNullTo(HashSet()) {
			if (it.substringBefore(':') == "reference") it.substringAfter(':') else null
		}
		val prevWrite = pendingClipboardWrite
		val summary = tr("objectOps.cutDone", unique.size)
		assetClipboardIds = emptyList()
		assetClipboardCut = false
		pendingClipboardWrite = vm.scope.launch {
			try {
				prevWrite?.join()
				workspace.cutProjectObjectsToClipboard(unique, summary, MutationAuthor.USER, null)
				objectClipboard = unique
				cutSnapshotActive = true
				vm.mutateState { s ->
					s.copy(
						statusText = summary,
						selectedDeformerId = if (s.selectedDeformerId in removedDeformers) null else s.selectedDeformerId,
						selectedReferenceId = if (s.selectedReferenceId in removedRefs) null else s.selectedReferenceId,
					)
				}
			} catch (cancelled: CancellationException) {
				throw cancelled
			} catch (failure: Exception) {
				vm.setErrorMessage(failure.message ?: failure.javaClass.simpleName)
			}
		}
		return true
	}

	fun pasteObjects(parent: String? = null): Boolean {
		modifierOwnerIn(emptyList(), parent = parent)?.let { owner ->
			vm.setErrorMessage(tr("canvas.hierarchy.modifierEditBlocked", owner.displayName))
			return false
		}
		val currentProjectId = vm._state.value.projectId
		val sharedMeta = CrossProjectClipboard.shared.latestObjectMeta()
		val puppet = vm._state.value.previewModel?.rig?.puppet
		val presentInPuppet = if (puppet == null) emptyList() else {
			val known = WorkspaceObjectEdits.objects(puppet).mapTo(HashSet()) { "${it.first}:${it.second}" }
			objectClipboard.filter { it in known }
		}
		val useSnapshotClipboard = sharedMeta != null && (
			cutSnapshotActive ||
				(sharedMeta.sourceProjectId != null && sharedMeta.sourceProjectId != currentProjectId) ||
				objectClipboard.isEmpty() ||
				presentInPuppet.isEmpty()
			)
		if (useSnapshotClipboard || pendingClipboardWrite?.isActive == true) {
			val workspace = vm.workspaceBackend as? DesktopWorkspace ?: return false
			val waitJob = pendingClipboardWrite
			vm.scope.launch {
				try {
					waitJob?.join()
					val outcome = workspace.pasteObjectsFromCrossProjectClipboard(parent, tr("objectOps.pastedCrossProject", 1))
					val status = if (outcome.createdParameterCount > 0) {
						tr("objectOps.pastedCrossProjectWithParams", outcome.pastedCount, outcome.createdParameterCount)
					} else {
						tr("objectOps.pastedCrossProject", outcome.pastedCount)
					}
					vm.mutateState { it.copy(statusText = status) }
				} catch (cancelled: CancellationException) {
					throw cancelled
				} catch (failure: Exception) {
					vm.setErrorMessage(failure.message ?: failure.javaClass.simpleName)
				}
			}
			return true
		}
		if (puppet == null) return false
		if (presentInPuppet.isEmpty()) {
			vm.setErrorMessage(tr("objectOps.nothingToPaste"))
			return false
		}
		val request = buildJsonObject {
			put("sources", vm.strings(presentInPuppet))
			parent?.let { put("parent", it) }
		}
		objectEdit(tr("objectOps.pasted", presentInPuppet.size), WorkspaceObjectEdits.PASTE, request)
		return true
	}

	fun meshDuplicationTargets(source: String): List<String> =
		selectedObjectTargets().filter { it.startsWith("mesh:") && it != "mesh:$source" }

	fun duplicateMesh(source: String, targets: List<String> = meshDuplicationTargets(source)) {
		if (targets.isEmpty()) return
		objectEdit(
			tr("objectOps.meshDuplicated", targets.size),
			WorkspaceObjectEdits.MESH_DUPLICATE,
			buildJsonObject {
				put("source", "mesh:$source")
				put("targets", vm.strings(targets))
			},
		)
	}

	fun findObjects(request: JsonObject): Result<List<WorkspaceObjectEdits.Match>> {
		val model = vm._state.value.previewModel ?: return Result.success(emptyList())
		return runCatching { WorkspaceObjectEdits.find(model, request) }
	}

	fun replaceObjects(request: JsonObject, count: Int) {
		val converted = findObjects(request).getOrNull().orEmpty()
			.filter { it.field == "id" }
			.map { RigIdConversion.Rename(it.kind, it.id, it.after) }
		val follow = followConvertedIds(converted)
		objectEdit(tr("objectOps.renamed", count), WorkspaceObjectEdits.RENAME, request) {
			objectDialog = null
			follow()
		}
	}

	fun convertObjectIds(renames: Map<String, String>) {
		if (renames.isEmpty()) return
		val follow = followConvertedIds(
			renames.map { (target, id) ->
				RigIdConversion.Rename(target.substringBefore(':'), target.substringAfter(':'), id)
			},
		)
		objectEdit(
			tr("objectOps.converted", renames.size),
			WorkspaceObjectEdits.CONVERT_ID,
			buildJsonObject {
				put(
					"renames",
					JsonArray(
						renames.map { (target, id) ->
							buildJsonObject { put("target", target); put("id", id) }
						},
					),
				)
			},
		) {
			objectDialog = null
			follow()
		}
	}

	private fun followConvertedIds(renames: List<RigIdConversion.Rename>): () -> Unit {
		if (renames.isEmpty()) return {}
		val parameters = renames.filter { it.kind == "parameter" }.associate { ParameterId(it.from) to ParameterId(it.to) }
		val deformers = renames.filter { it.namespace == "deformer" }.associate { it.from to it.to }
		val objects = renames.associate { "${it.kind}:${it.from}" to "${it.kind}:${it.to}" }
		fun <V> Map<ParameterId, V>.renamed() = if (parameters.isEmpty()) this else mapKeys { parameters[it.key] ?: it.key }
		fun Set<ParameterId>.renamed() = if (parameters.isEmpty()) this else mapTo(HashSet()) { parameters[it] ?: it }
		val before = vm._state.value
		val values = before.parameterValues.renamed()
		val preview = before.previewParameterValues.renamed()
		val locked = before.lockedParameters.renamed()
		val poses = before.workspaces.associate { w ->
			w.id to w.pose?.let { p ->
				p.copy(
					parameterValues = p.parameterValues.renamed(),
					lockedParameters = p.lockedParameters.renamed(),
					previewParameterValues = p.previewParameterValues.renamed(),
				)
			}
		}
		return {
			objectClipboard = objectClipboard.map { objects[it] ?: it }
			vm.mutateState { s ->
				s.copy(
					parameterValues = if (parameters.isEmpty()) s.parameterValues else s.parameterValues + values.filterKeys { it in parameters.values },
					previewParameterValues = if (parameters.isEmpty()) s.previewParameterValues else s.previewParameterValues + preview.filterKeys { it in parameters.values },
					lockedParameters = if (parameters.isEmpty()) s.lockedParameters else s.lockedParameters + locked.filter { it in parameters.values },
					deformerVisibility = if (deformers.isEmpty()) s.deformerVisibility else s.deformerVisibility.mapKeys { deformers[it.key] ?: it.key },
					workspaces = if (parameters.isEmpty()) s.workspaces else s.workspaces.map { w -> poses[w.id]?.let { w.copy(pose = it) } ?: w },
				)
			}
		}
	}

	private fun objectEdit(summary: String, operation: String, request: JsonObject, done: () -> Unit = {}) {
		val workspace = vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen } ?: return
		val port: WorkspaceDocumentPort = workspace
		vm.runWorkspaceCommand(after = { done(); vm.mutateState { it.copy(statusText = summary) } }) { state ->
			port.applyDocumentEdits(state, summary, listOf(WorkspaceDocumentOperation(operation, request)), MutationAuthor.USER)
		}
	}
}
