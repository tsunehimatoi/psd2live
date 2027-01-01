/** Controller for AssetPool actions, texture enhance commits, and layer layout commands. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceExecution
import io.github.psd2live.application.WorkspaceLayoutEdits
import io.github.psd2live.application.WorkspaceMaterialQueries
import io.github.psd2live.application.WorkspaceRasterEdits
import io.github.psd2live.application.WorkspaceReadPort
import io.github.psd2live.application.assetbridge.EnhanceScope
import io.github.psd2live.core.LayerVariant
import io.github.psd2live.core.SplitCutCurve
import io.github.psd2live.core.SplitMeshRebuildMode
import io.github.psd2live.document.LayerType
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

/**
 * Single-source AssetPool & layout operations controller extracted from [PSD2LiveViewModel].
 * Houses explicit AssetPool fork ([makeAssetUnique]), Texture Enhance commit,
 * layout project creation, layer tagging/reordering/variant/mesh-rebuild/split commands.
 */
internal class AssetLibraryController(private val vm: PSD2LiveViewModel) {

	/** Explicitly decouples shared asset references on [layerIds] into unique editable pixel copies. */
	fun makeAssetUnique(layerIds: Collection<String>) {
		if (layerIds.isEmpty()) return
		vm.unlinkMaterials(layerIds)
	}

	fun openTextureEnhance(enhanceScope: EnhanceScope = EnhanceScope.AllBitmapLayers) {
		val current = vm._state.value
		val (layoutState, extraTags) = TextureEnhanceController.layoutStateFromUi(current) ?: return
		val curUi = vm.textureEnhance.uiState.value
		if (!curUi.runtimeInstalling && curUi.stage != TextureEnhanceStage.RUNNING) {
			vm.textureEnhance.openSession(layoutState, extraTags, enhanceScope)
		}
		vm.showPage(AppPage.TEXTURE_ENHANCE, TEXTURE_ENHANCE_CONTENT)
	}

	fun dismissTextureEnhance() {
		vm.textureEnhance.cancelRun()
		vm.textureEnhance.cancelInstall()
		vm.closePage(AppPage.TEXTURE_ENHANCE)
		vm.mutateState { it.copy(focusCanvasRequest = it.focusCanvasRequest + 1) }
	}

	fun applyTextureEnhance(onDone: (Result<Unit>) -> Unit = {}) {
		vm.scope.launch {
			val backend = vm.workspaceBackend
			if (backend == null) {
				onDone(Result.failure(IllegalStateException("Project workspace unavailable")))
				return@launch
			}
			vm._state.first { !it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy }
			vm.mutateState { it.copy(canvasEditBusy = true) }
			try {
				val view = backend.captureTextures()
				val port: WorkspaceDocumentPort = backend
				val count = vm.textureEnhance.uiState.value.approvedResults.size
				val summary = tr("enhance.commit.summary", count)
				val result = withContext(
					Dispatchers.Default + WorkspaceExecution(view.projectId, view.state, MutationAuthor.USER),
				) {
					vm.textureEnhance.commitApproved(
						documentPort = port,
						documentState = view.state,
						summary = summary,
						fit = vm._state.value.textureWorkspace.replaceFit,
						author = MutationAuthor.USER,
					)
				}
				result.fold(
					onSuccess = {
						vm.atlasWorkspace.updateTextureWorkspace { it.copy(revision = it.revision + 1) }
						vm.closePage(AppPage.TEXTURE_ENHANCE)
						vm.mutateState {
							it.copy(
								statusText = summary,
								focusCanvasRequest = it.focusCanvasRequest + 1,
							)
						}
						onDone(Result.success(Unit))
					},
					onFailure = { err -> onDone(Result.failure(err)) },
				)
			} catch (cancel: CancellationException) {
				throw cancel
			} catch (e: Exception) {
				onDone(Result.failure(e))
			} finally {
				vm.mutateState { it.copy(canvasEditBusy = false) }
			}
		}
	}

	fun createLayoutProject(width: Int, height: Int) {
		val workspace = vm.workspaceBackend ?: return
		vm.withSavedChanges {
			vm.scope.launch {
				try {
					workspace.createLayoutProject(width, height, discardUnsaved = true)
					vm.leaveStartPage()
					vm.openWorkspacePreset(WorkspacePreset.LAYOUT)
				} catch (failure: Exception) {
					if (failure is CancellationException) throw failure
					vm.setErrorMessage(failure.message)
				}
			}
		}
	}

	fun exportMaterialFolder(folderId: String, path: Path) {
		val queries = (vm.workspaceBackend as? WorkspaceReadPort)?.captureQueries() ?: return
		val layout = queries.layoutState() ?: return
		vm.scope.launch {
			try {
				val (bytes, count) = withContext(Dispatchers.Default) { WorkspaceMaterialQueries.psd(layout, folderId) }
				withContext(Dispatchers.IO) { Files.write(path, bytes) }
				vm.setStatusText(tr("materials.exported", count, path.fileName.toString()))
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message)
			}
		}
	}

	fun tagLayers(
		layerIds: List<String>,
		set: Set<String>? = null,
		add: Set<String> = emptySet(),
		remove: Set<String> = emptySet(),
	) {
		if (layerIds.isEmpty() || (set == null && add.isEmpty() && remove.isEmpty())) return
		val workspace = vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen } ?: return
		val port: WorkspaceDocumentPort = workspace
		vm.runWorkspaceCommand { state ->
			port.applyDocumentEdits(
				state,
				tr("layers.tags.summary", layerIds.size),
				listOf(
					WorkspaceDocumentOperation(
						WorkspaceLayoutEdits.TAG,
						buildJsonObject {
							put("layer_ids", vm.strings(layerIds))
							if (set != null) put("set", vm.strings(set))
							if (add.isNotEmpty()) put("add", vm.strings(add))
							if (remove.isNotEmpty()) put("remove", vm.strings(remove))
						},
					),
				),
				MutationAuthor.USER,
			)
		}
	}

	fun reorderableSelection(state: PSD2LiveState = vm._state.value): List<String> {
		val generation = state.layout.generation
		return (listOfNotNull(state.selectedLayerId) + state.selectedLayerIds).distinct()
			.filter { !generation.generated || it in generation.pendingLayerIds || it in state.layout.referenceLayerIds }
	}

	fun referenceSelection(state: PSD2LiveState = vm._state.value): List<String> {
		val conversion = state.referenceSelectionConversion()
		return if (conversion.enabled) conversion.layerIds else emptyList()
	}

	fun markLayersReference(layerIds: Collection<String>, reference: Boolean) {
		if (layerIds.isEmpty()) return
		vm.materials.layoutEdit(
			tr(if (reference) "layers.reference.marked" else "layers.reference.unmarked", layerIds.size),
			WorkspaceLayoutEdits.MARK_REFERENCE,
			buildJsonObject { put("layer_ids", vm.strings(layerIds)); put("reference", reference) },
		)
	}

	fun toggleSelectedLayersReference(): Boolean {
		val conversion = vm._state.value.referenceSelectionConversion()
		if (!conversion.enabled) return false
		markLayersReference(conversion.layerIds, conversion.toReference)
		return true
	}

	fun reorderSelectedLayers(to: String): Boolean {
		val ids = reorderableSelection()
		if (ids.isEmpty()) return false
		vm.materials.layoutEdit(
			tr("layers.reorder.summary", ids.size),
			WorkspaceLayoutEdits.REORDER,
			buildJsonObject { put("layer_ids", vm.strings(ids)); put("to", to) },
		)
		return true
	}

	fun setLayerVariant(layerId: String, variant: LayerVariant) {
		val workspace = vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen } ?: return
		val port: WorkspaceDocumentPort = workspace
		vm.runWorkspaceCommand { state ->
			port.applyDocumentEdits(
				state,
				tr("layers.variant.summary"),
				listOf(
					WorkspaceDocumentOperation(
						WorkspaceLayoutEdits.VARIANT,
						buildJsonObject {
							put("layer_id", layerId)
							put(
								"variant",
								when (variant.type) {
									LayerType.PRESET -> "none"
									LayerType.TOGGLE -> "toggle"
									LayerType.SWITCH -> "switch"
								},
							)
							if (variant.type != LayerType.PRESET) {
								put("parameter", variant.parameter)
								put("switch_id", variant.switchId)
							}
						},
					),
				),
				MutationAuthor.USER,
			)
		}
	}

	fun rebuildLayerMesh(layerId: String) {
		val workspace = vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen } ?: return
		val port: WorkspaceDocumentPort = workspace
		val name = vm._state.value.analysis?.source?.layers?.firstOrNull { it.id.raw == layerId }?.name ?: layerId
		vm.runWorkspaceCommand { state ->
			port.applyDocumentEdits(
				state,
				tr("mesh.rebuild.summary", name),
				listOf(WorkspaceDocumentOperation(WorkspaceRasterEdits.REBUILD_MESH, buildJsonObject { put("layer_id", layerId) })),
				MutationAuthor.USER,
			)
		}
	}

	fun commitArtMeshSplit(
		layerId: String,
		curves: List<SplitCutCurve>,
		names: List<String>,
		rebuildMode: SplitMeshRebuildMode,
		onCommitted: () -> Unit = {},
	) {
		val workspace = vm.workspaceBackend?.takeUnless { vm.editorSessions.anyOpen } ?: return
		val port: WorkspaceDocumentPort = workspace
		val layerName = vm._state.value.analysis?.source?.layers?.firstOrNull { it.id.raw == layerId }?.name ?: layerId
		val req = buildJsonObject {
			put("layer_id", JsonPrimitive(layerId))
			put("curves", JsonArray(curves.map { it.toJson() }))
			put("names", JsonArray(names.map { JsonPrimitive(it) }))
			put("rebuild_mode", JsonPrimitive(rebuildMode.jsonName))
		}
		vm.runWorkspaceCommand(after = { onCommitted() }) { state ->
			port.applyDocumentEdits(
				state,
				tr("editor.split.commitSummary", layerName, names.size),
				listOf(WorkspaceDocumentOperation("source_split_curves", req)),
				MutationAuthor.USER,
			)
		}
	}
}
