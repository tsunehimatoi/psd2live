package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceDocumentPort
import io.github.psd2live.application.WorkspaceExecution
import io.github.psd2live.application.WorkspaceInitialModifiers
import io.github.psd2live.application.WorkspaceInitialPreset
import io.github.psd2live.application.WorkspaceMaterialPixels
import io.github.psd2live.application.WorkspacePaintRaster
import io.github.psd2live.application.WorkspacePartitionEdits
import io.github.psd2live.application.WorkspaceSourcePort
import io.github.psd2live.core.MeshFillStrokeOptions
import io.github.psd2live.core.MouthLipLayer
import io.github.psd2live.core.PaintSpace
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.core.StableIds
import io.github.psd2live.core.paint.AssetPaintEngine
import io.github.psd2live.core.paint.PaintOverflowBounds
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.tr
import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceProjectSnapshot
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.PaintSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.util.Base64

/**
 * Immediate-Mode canvas/asset paint, off-EDT overflow detection, contour fill/stroke, depth split,
 * and mesh component split controller extracted from [PSD2LiveViewModel].
 */
internal class PaintController(private val vm: PSD2LiveViewModel) {

	private enum class MeshSplitTrigger { IMPORT, MESH_SETTINGS, LAYER_MENU, MODEL_MENU }

	/** A missing layer list means the whole model. An import always supplies its own layer IDs. */
	private data class MeshSplitRequest(val trigger: MeshSplitTrigger, val layerIds: List<String>? = null)

	private val meshSplitQueue = ArrayDeque<MeshSplitRequest>()
	private var activeMeshSplitRequest: MeshSplitRequest? = null
	private val meshSplitCheck by lazy { MeshSplitCheck(vm.scope) }
	private val meshSplitChecking get() = meshSplitCheck.running
	private var meshSplitApplying = false
	internal var presetsApplying = false
	internal val importPresetContinuation = ImportPresetContinuation()
	private var overflowDetectJob: Job? = null
	private var paintCommitTail: Job? = null
	private val pendingCommitSessions = HashSet<PaintSession>()

	var pendingMeshSplit by mutableStateOf<PSD2LiveViewModel.MeshSplitOffer?>(null)
		private set
	var pendingMeshSplitBatch by mutableStateOf<PSD2LiveViewModel.MeshSplitBatchOffer?>(null)
		private set
	var pendingDepthSplit by mutableStateOf<PSD2LiveViewModel.DepthSplitOffer?>(null)
		private set
	var pendingMeshFillStroke by mutableStateOf<PSD2LiveViewModel.MeshFillStrokeOffer?>(null)
		private set

	private val meshSplitsBlocked: Boolean
		get() = meshSplitChecking || meshSplitApplying || presetsApplying ||
			pendingMeshSplit != null || pendingMeshSplitBatch != null

	fun clearOnProjectSwitch() {
		overflowDetectJob?.cancel()
		overflowDetectJob = null
		importPresetContinuation.clear()
		meshSplitCheck.cancel()
		pendingMeshSplit = null
		pendingMeshSplitBatch = null
		meshSplitQueue.clear()
		activeMeshSplitRequest = null
		pendingDepthSplit = null
		pendingMeshFillStroke = null
	}

	fun resetCanvasPaintSessions() {
		overflowDetectJob?.cancel()
		overflowDetectJob = null
		pendingDepthSplit = null
		pendingMeshFillStroke = null
		clearPaintOverflow()
		vm.editorsSnapshot().forEach { it.resetPaintSession() }
	}

	fun close() {
		overflowDetectJob?.cancel()
		overflowDetectJob = null
		meshSplitCheck.cancel()
	}

	fun clearPaintOverflow() {
		if (vm._state.value.paintOverflow != null) {
			vm.mutateState { it.copy(paintOverflow = null) }
		}
	}

	/**
	 * Runs [AssetPaintEngine.detectDrawableOverflow] strictly off the EDT on [Dispatchers.Default]
	 * and stores any detected [PaintOverflowBounds] in [PSD2LiveState.paintOverflow] so the canvas
	 * draws a dashed overflow outline and offers a one-click "Expand / Rebuild Mesh" button.
	 */
	fun detectOverflowAsync(layerId: String) {
		overflowDetectJob?.cancel()
		val generation = vm._state.value.projectOpenGeneration
		overflowDetectJob = vm.scope.launch {
			val cur = vm._state.value
			val preview = cur.previewModel ?: return@launch
			val drawable = preview.rig.puppet.drawables.firstOrNull {
				preview.rig.ownLayerIdByDrawableId[it.id.raw] == layerId || it.id.raw == layerId
			} ?: return@launch
			val assets = cur.assets
			val alphaThreshold = if (preview.config.alphaCoverageFor(layerId)) 0 else preview.config.alphaThresholdFor(layerId)
			val overflow = withContext(Dispatchers.Default) {
				AssetPaintEngine.detectDrawableOverflow(
					drawable = drawable,
					rig = preview.rig,
					source = preview.analysis.source,
					assets = assets,
					atlas = preview.atlas,
					alphaThreshold = alphaThreshold,
				)
			}
			if (vm._state.value.projectOpenGeneration != generation) return@launch
			if (overflow != null) {
				vm.mutateState {
					it.copy(
						paintOverflow = PaintOverflowIndicator(layerId, overflow),
						statusText = tr("editor.paint.meshOverflow", overflow.overflowPixelCount),
					)
				}
			} else if (vm._state.value.paintOverflow?.layerId == layerId) {
				vm.mutateState { it.copy(paintOverflow = null) }
			}
		}
	}

	/** Explicitly expands/rebuilds the mesh of the layer currently flagged with paint overflow. */
	fun expandRebuildOverflowMesh(layerId: String? = vm._state.value.paintOverflow?.layerId) {
		val target = layerId ?: return
		clearPaintOverflow()
		vm.assetLibrary.rebuildLayerMesh(target)
	}

	suspend fun applyCommittedPaint(updatedPreview: RigPreviewModel, summary: String) {
		vm.mutateState {
			with(vm) {
				it.copy(
					previewModel = updatedPreview,
					analysis = updatedPreview.analysis,
					rigEdits = updatedPreview.config.rigEdits,
					previewModelDirty = true,
					projectDirty = true,
				).withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint")
			}
		}
		vm.refreshSdkSession(updatedPreview)
		vm.commitEditorChange(summary)?.await()
	}

	/** Paint tools resume from the authoritative model only after their queued commit has completed. */
	fun capturePaintExpectation(): WorkspaceProjectSnapshot? =
		vm.workspaceBackend?.snapshot()?.takeIf { it.loaded }

	fun beginPaintSession(layerId: String): PaintSession? {
		val backend = vm.workspaceBackend ?: return null
		val expected = backend.snapshot().takeIf { it.loaded } ?: return null
		val expectedState = expected.state ?: return null
		val material = layerId.removePrefix(PaintSession.MATERIAL_PREFIX).takeIf { it != layerId }
		val cur = vm._state.value
		val preview = cur.previewModel
		val resolvedLayer = preview?.rig?.layerIdByDrawableId?.get(layerId) ?: layerId
		if (material == null && MouthLipLayer.isLipId(resolvedLayer)) {
			vm.setErrorMessage(tr("editor.paint.generatedLip"))
			return null
		}
		return try {
			if (material != null) {
				val item = cur.assets.asset(material)
					?: throw IllegalArgumentException("Material not found: $material")
				require(!item.isReadOnly) { "Read-only generated asset cannot be painted directly: $material" }
				val raster = item.raster
				val image = BufferedImage(raster.width, raster.height, BufferedImage.TYPE_INT_ARGB)
				val rgba = raster.rgba
				val dst = (image.raster.dataBuffer as java.awt.image.DataBufferInt).data
				var o = 0
				for (i in dst.indices) {
					dst[i] = ((rgba[o + 3].toInt() and 255) shl 24) or
						((rgba[o].toInt() and 255) shl 16) or
						((rgba[o + 1].toInt() and 255) shl 8) or
						(rgba[o + 2].toInt() and 255)
					o += 4
				}
				PaintSession(
					projectId = expected.projectId,
					workspaceState = expectedState,
					layerId = PaintSession.MATERIAL_PREFIX + material,
					layerName = item.name,
					image = image,
					materialId = material,
					paintsMaterial = true,
				)
			} else {
				val activePreview = preview ?: throw IllegalStateException("No model loaded for painting")
				val source = activePreview.analysis.source
				val sourceLayer = source.layers.singleOrNull { it.id.raw == resolvedLayer }
					?: source.layers.singleOrNull { it.id.raw == layerId }
					?: throw IllegalArgumentException("Source layer not found: $layerId")
				val space = PaintSpace.of(sourceLayer, source.widthPx, source.heightPx)
				val image = space.image(sourceLayer)
				PaintSession(
					projectId = expected.projectId,
					workspaceState = expectedState,
					layerId = sourceLayer.id.raw,
					layerName = sourceLayer.name,
					image = image,
					space = space,
					canvasWidth = source.widthPx,
					canvasHeight = source.heightPx,
					materialId = cur.layerAssetIds[sourceLayer.id.raw]?.raw,
					paintsMaterial = false,
				)
			}
		} catch (failure: Exception) {
			vm.setErrorMessage(failure.message ?: "Could not begin paint session")
			null
		}
	}

	fun savePaintSession(
		session: PaintSession,
		rebuildMesh: Boolean,
		preserveSourceRaster: Boolean,
		summary: String,
		onCommitted: () -> Unit,
		onFailed: () -> Unit = {},
	) {
		if (vm.workspaceBackend == null) {
			session.retryCommit()
			vm.setErrorMessage("Project workspace unavailable")
			onFailed()
			return
		}
		if (!synchronized(pendingCommitSessions) { pendingCommitSessions.add(session) }) {
			return
		}
		val generation = vm._state.value.projectOpenGeneration
		val prev = paintCommitTail
		val job = vm.scope.launch {
			var acquiredBusy = false
			try {
				prev?.join()
				while (true) {
					val cur = vm._state.value
					if (cur.projectOpenGeneration != generation) {
						session.retryCommit()
						return@launch
					}
					if (!cur.workspaceEditBusy && !cur.editorDraftBusy && !cur.canvasEditBusy) {
						break
					}
					vm._state.first {
						it.projectOpenGeneration != generation ||
							(!it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy)
					}
				}
				val backend = vm.workspaceBackend ?: run {
					session.retryCommit()
					vm.setErrorMessage("Project workspace unavailable")
					onFailed()
					return@launch
				}
				val snapshot = backend.snapshot()
				if (!snapshot.loaded || snapshot.projectId != session.projectId) {
					session.retryCommit()
					return@launch
				}
				val state = snapshot.state ?: run {
					session.retryCommit()
					vm.setErrorMessage("Project workspace state unavailable")
					onFailed()
					return@launch
				}
				vm.mutateState { it.copy(canvasEditBusy = true) }
				acquiredBusy = true
				withContext(Dispatchers.Default + WorkspaceExecution(session.projectId, state, MutationAuthor.USER)) {
					val ctx = currentCoroutineContext()
					if (session.paintsMaterial) {
						val materialId = requireNotNull(session.materialId) { "Material paint session has no materialId" }
						val raster = session.freezeMaterialRaster()
						val op = WorkspaceDocumentOperation(
							WorkspaceMaterialPixels.SET_PIXELS,
							buildJsonObject {
								put("id", materialId)
								put("rgba_base64", Base64.getEncoder().encodeToString(raster.rgba))
								put("width", raster.width)
								put("height", raster.height)
							},
						)
						val docPort: WorkspaceDocumentPort = backend
						docPort.applyDocumentEdits(state, summary, listOf(op), MutationAuthor.USER)
					} else {
						val raster = session.freezeLayerRaster(rebuildMesh, preserveSourceRaster) { ctx.ensureActive() }
						backend.commitPaintRaster(state, raster)
					}
					session.finishCommit()
				}
				vm.mutateState { with(vm) { it.withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint") } }
				if (rebuildMesh) {
					clearPaintOverflow()
				}
				onCommitted()
			} catch (failure: Exception) {
				session.retryCommit()
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message ?: "Could not save paint changes")
				onFailed()
			} finally {
				synchronized(pendingCommitSessions) { pendingCommitSessions.remove(session) }
				if (acquiredBusy) {
					vm.mutateState { it.copy(canvasEditBusy = false) }
				}
			}
		}
		paintCommitTail = job
	}

	fun savePaintRaster(
		request: WorkspacePaintRaster,
		expected: WorkspaceProjectSnapshot?,
		summary: String,
		onCommitted: () -> Unit,
	) {
		if (vm.workspaceBackend == null) {
			vm.setErrorMessage("Project workspace unavailable")
			return
		}
		val captured = expected ?: run {
			vm.setErrorMessage("Paint session has no captured workspace state")
			return
		}
		val generation = vm._state.value.projectOpenGeneration
		val prev = paintCommitTail
		val job = vm.scope.launch {
			var acquiredBusy = false
			try {
				prev?.join()
				while (true) {
					val cur = vm._state.value
					if (cur.projectOpenGeneration != generation) return@launch
					if (!cur.workspaceEditBusy && !cur.editorDraftBusy && !cur.canvasEditBusy) break
					vm._state.first {
						it.projectOpenGeneration != generation ||
							(!it.workspaceEditBusy && !it.editorDraftBusy && !it.canvasEditBusy)
					}
				}
				val workspace = vm.workspaceBackend ?: run {
					vm.setErrorMessage("Project workspace unavailable")
					return@launch
				}
				vm.mutateState { it.copy(canvasEditBusy = true) }
				acquiredBusy = true
				withContext(Dispatchers.Default + WorkspaceExecution(captured.projectId, captured.state, MutationAuthor.USER)) {
					workspace.commitPaintRaster(captured.state, request)
				}
				vm.mutateState { with(vm) { it.withLog(tr("editor.paint.applied", summary), level = LogLevel.INFO, tag = "Paint") } }
				onCommitted()
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message ?: "Could not save paint changes")
			} finally {
				if (acquiredBusy) {
					vm.mutateState { it.copy(canvasEditBusy = false) }
				}
			}
		}
		paintCommitTail = job
	}

	// ---- Contour Fill / Stroke Dialog ----

	fun requestPaintFillStroke(editor: CanvasEditor) {
		val current = vm._state.value
		if (current.isBusy || current.workspaceEditBusy) return
		val session = editor.paintSession ?: return
		val sampled = editor.samplePaintDominantColor()
		pendingMeshFillStroke = PSD2LiveViewModel.MeshFillStrokeOffer(
			workspaceId = current.activeWorkspace.id,
			editor = editor,
			session = session,
			sampledColor = sampled,
		)
	}

	fun dismissMeshFillStroke() {
		pendingMeshFillStroke = null
	}

	fun applyPaintFillStroke(options: MeshFillStrokeOptions) {
		val offer = pendingMeshFillStroke ?: return
		pendingMeshFillStroke = null
		val current = vm._state.value
		if (current.projectId != offer.session.projectId || current.activeWorkspace.id != offer.workspaceId) return
		offer.editor.applyContourFillStroke(options, expectedSession = offer.session)
	}

	// ---- Depth Split ----

	fun depthSplitMiddleIds(drawableId: String): List<String> {
		val current = vm._state.value
		val preview = current.previewModel ?: return emptyList()
		val selected = current.selectedLayerIds.ifEmpty { setOfNotNull(current.selectedLayerId) }
		fun isSelected(id: String) = id in selected || preview.rig.layerIdByDrawableId[id] in selected
		if (!isSelected(drawableId)) return emptyList()
		return preview.rig.puppet.drawables.filter {
			it.id.raw != drawableId && it.mesh != null && isSelected(it.id.raw)
		}.map { it.id.raw }
	}

	fun requestDepthSplit(drawableId: String) {
		val current = vm._state.value
		if (current.isBusy || current.workspaceEditBusy) return
		val preview = current.previewModel ?: return
		if (preview.rig.puppet.drawables.none { it.id.raw == drawableId && it.mesh != null }) return
		if (vm.canvasEditor.paintSession?.isDirty == true) {
			vm.setErrorMessage(tr("editor.depthSplit.pendingPaint"))
			return
		}
		val expected = vm.workspaceBackend?.snapshot() ?: return
		val middleIds = depthSplitMiddleIds(drawableId)
		if (middleIds.isNotEmpty()) {
			pendingDepthSplit = null
			createDepthSplit(
				PSD2LiveViewModel.DepthSplitOffer(
					preview, drawableId, current.activeWorkspace.id,
					current.activeCanvas.id, middleIds.first(), expected,
				),
				middleIds,
			)
			return
		}
		val others = preview.rig.puppet.drawables.filter { it.id.raw != drawableId && it.mesh != null }
		val selected = others.firstOrNull {
			it.id.raw in current.selectedLayerIds ||
				preview.rig.layerIdByDrawableId[it.id.raw] in current.selectedLayerIds
		}
		val neck = others.firstOrNull { d ->
			preview.analysis.layers.any {
				it.source.id.raw == preview.rig.layerIdByDrawableId[d.id.raw] && it.semantic.tag == SemanticTag.NECK
			}
		}
		pendingDepthSplit = PSD2LiveViewModel.DepthSplitOffer(
			preview, drawableId, current.activeWorkspace.id,
			current.activeCanvas.id, selected?.id?.raw ?: neck?.id?.raw, expected,
		)
	}

	fun dismissDepthSplit() {
		pendingDepthSplit = null
	}

	fun confirmDepthSplit(middleId: String) {
		val offer = pendingDepthSplit ?: return
		if (vm._state.value.workspaceEditBusy) return
		pendingDepthSplit = null
		createDepthSplit(offer, listOf(middleId))
	}

	private fun createDepthSplit(offer: PSD2LiveViewModel.DepthSplitOffer, middleIds: List<String>) {
		if (vm._state.value.previewModel !== offer.preview) {
			vm.setErrorMessage(tr("editor.depthSplit.changed"))
			return
		}
		val port: WorkspaceSourcePort = vm.workspaceBackend ?: return
		val frontLayerId = StableIds.fresh(StableIds.stem("depth:", offer.sourceId, middleIds)) { id ->
			offer.preview.analysis.layers.any { it.source.id.raw == id }
		}
		val request = buildJsonObject {
			put("source_id", offer.sourceId)
			put("front_layer_id", frontLayerId)
			put("middle_ids", JsonArray(middleIds.map { JsonPrimitive(it) }))
			val name = offer.preview.rig.puppet.drawables.single { it.id.raw == offer.sourceId }.name
			put("names", JsonArray(listOf(tr("editor.depthSplit.backName", name), tr("editor.depthSplit.frontName", name)).map { JsonPrimitive(it) }))
		}
		vm.mutateState { it.copy(canvasEditBusy = true, statusText = tr("editor.depthSplit.working")) }
		vm.scope.launch {
			try {
				val result = withContext(Dispatchers.Default + WorkspaceExecution(offer.expected.projectId, offer.expected.state, MutationAuthor.USER)) {
					port.splitDepth(requireNotNull(offer.expected.state), request)
				}
				vm.sceneHierarchy.revealCanvasLayers(result.state, offer.workspaceId, offer.canvasId, result.affectedLayerIds)
				vm.updateCanvasPresentation(offer.workspaceId, offer.canvasId, CanvasMode.EDIT) {
					it.copy(selectedLayerId = frontLayerId, selectedLayerIds = setOf(frontLayerId), selectedDeformerId = null)
				}
				if (vm._state.value.activeWorkspace.id == offer.workspaceId && vm._state.value.activeCanvas.id == offer.canvasId) {
					vm.setCanvasMode(offer.canvasId, CanvasMode.EDIT)
					val editor = vm.canvasEditorFor(offer.canvasId)
					editor.activateTool(CanvasTool.PAINT_ERASER)
					editor.startPaintSession(frontLayerId, forceReload = true)
					vm.requestCanvasFocus(offer.canvasId)
				}
			} catch (failure: Exception) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(failure.message ?: tr("editor.depthSplit.failed"))
			} finally {
				vm.mutateState { it.copy(canvasEditBusy = false) }
			}
		}
	}

	// ---- Mesh Component Split Queue ----

	fun offerImportMeshSplit(layerIds: List<String>) {
		if (layerIds.isEmpty() || !vm._state.value.autoDetectMeshSplitsOnImport) return
		enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.IMPORT, layerIds))
	}

	fun offerMeshSplitAfterMeshSettings(layerId: String) =
		enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.MESH_SETTINGS, listOf(layerId)))

	fun requestMeshSplitScan() = enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.MODEL_MENU))

	fun requestMeshSplit(layerId: String) {
		if (pendingMeshSplit?.layerId == layerId || pendingMeshSplitBatch?.splits?.any { it.layerId == layerId } == true) return
		enqueueMeshSplit(MeshSplitRequest(MeshSplitTrigger.LAYER_MENU, listOf(layerId)))
	}

	private fun enqueueMeshSplit(request: MeshSplitRequest) {
		if (request == activeMeshSplitRequest || request in meshSplitQueue) return
		meshSplitQueue.addLast(request)
		resumeMeshSplits()
	}

	private fun reportMeshSplitCheckFailure(failure: Throwable) {
		val message = tr("error.meshSplitCheckFailed", workspaceFailureMessage(failure))
		vm.mutateState { with(vm) { it.withLog(message, level = LogLevel.ERROR, tag = "MeshSplit").copy(errorMessage = message) } }
	}

	private suspend fun detectMeshSplits(preview: RigPreviewModel, layerIds: List<String>, fromImport: Boolean): List<PSD2LiveViewModel.MeshSplitOffer> {
		val expected = vm.workspaceBackend?.snapshot()
		return withContext(Dispatchers.Default) {
			val context = currentCoroutineContext()
			layerIds.mapNotNull { id ->
				context.ensureActive()
				val plan = WorkspacePartitionEdits.componentPlan(preview, id) { context.ensureActive() } ?: return@mapNotNull null
				val source = preview.analysis.source.layers.firstOrNull { it.id.raw == id }
					?: preview.analysis.layers.first { it.source.id.raw == id }.source
				PSD2LiveViewModel.MeshSplitOffer(id, source.name, plan, preview, expected, fromImport)
			}
		}
	}

	fun applyMeshSplitBatch(decisions: List<PSD2LiveViewModel.LayerSplitDecision>) {
		val offer = pendingMeshSplitBatch ?: return
		confirmMeshSplits(offer.preview, decisions)
	}

	fun dismissMeshSplitBatch() {
		if (pendingMeshSplitBatch != null) dismissMeshSplit()
	}

	fun dismissMeshSplit() {
		pendingMeshSplit = null
		pendingMeshSplitBatch = null
		activeMeshSplitRequest = null
		resumeMeshSplits()
	}

	fun resumeMeshSplits() {
		checkNextMeshSplit()
		val choices = importPresetContinuation.take(
			vm._state.value.projectOpenGeneration,
			meshSplitsBlocked || meshSplitQueue.isNotEmpty(),
		) ?: return
		val expected = vm.currentWorkspaceState() ?: return
		presetsApplying = true
		vm.saveDocumentEdits(
			expected,
			tr("modifier.switch"),
			listOf(
				WorkspaceDocumentOperation(
					"modifier_initialize",
					buildJsonObject {
						put("modifiers", choices.initialMode().name.lowercase())
						if (choices.initialMode() == WorkspaceInitialModifiers.CUSTOM) {
							put("preset", Json.encodeToJsonElement(WorkspaceInitialPreset.serializer(), choices.initialPreset()))
						}
					},
				),
			),
		) { failure ->
			presetsApplying = false
			if (failure != null) vm.setErrorMessage(failure)
			resumeMeshSplits()
		}
	}

	private fun checkNextMeshSplit() {
		if (meshSplitsBlocked) return
		while (meshSplitQueue.isNotEmpty()) {
			val request = meshSplitQueue.removeFirst()
			val fromImport = request.trigger == MeshSplitTrigger.IMPORT
			if (fromImport && !vm._state.value.autoDetectMeshSplitsOnImport) continue
			val preview = vm._state.value.previewModel ?: continue
			val manual = request.trigger == MeshSplitTrigger.MODEL_MENU || request.trigger == MeshSplitTrigger.LAYER_MENU
			if (preview.config.atlas.mode == io.github.psd2live.document.atlas.AtlasMode.EXTERNAL) {
				if (manual) vm.setErrorMessage(tr("editor.meshSplit.authored"))
				continue
			}
			val layerIds = request.layerIds ?: preview.analysis.source.layers.map { it.id.raw }
			val previousStatus = vm._state.value.statusText
			val scanningStatus = tr("start.splits.scanning")
			if (manual || fromImport) vm.setStatusText(scanningStatus)
			activeMeshSplitRequest = request
			meshSplitCheck.start(
				action = { detectMeshSplits(preview, layerIds, fromImport) },
				completed = { offers ->
					if (vm._state.value.previewModel !== preview) {
						meshSplitQueue.addFirst(request)
					} else when {
						offers.size == 1 -> pendingMeshSplit = offers.single()
						offers.size > 1 -> pendingMeshSplitBatch = PSD2LiveViewModel.MeshSplitBatchOffer(preview, offers)
						request.trigger == MeshSplitTrigger.MODEL_MENU -> vm.setStatusText(tr("start.splits.none"))
						request.trigger == MeshSplitTrigger.LAYER_MENU -> vm.setStatusText(tr("editor.meshSplit.none"))
						else -> Unit
					}
				},
				failed = { reportMeshSplitCheckFailure(it) },
				finished = {
					if (vm._state.value.statusText == scanningStatus) vm.setStatusText(previousStatus)
					if (pendingMeshSplit == null && pendingMeshSplitBatch == null) activeMeshSplitRequest = null
					resumeMeshSplits()
				},
			)
			return
		}
	}

	fun confirmMeshSplit(names: List<String>, sides: List<Side>) {
		val offer = pendingMeshSplit ?: return
		confirmMeshSplits(offer.preview, listOf(PSD2LiveViewModel.LayerSplitDecision(offer, names, sides)))
	}

	private fun confirmMeshSplits(preview: RigPreviewModel, decisions: List<PSD2LiveViewModel.LayerSplitDecision>) {
		val valid = validSplitDecisions(decisions)
		if (valid.isEmpty()) return
		val request = activeMeshSplitRequest
		val generation = vm._state.value.projectOpenGeneration
		meshSplitApplying = true
		pendingMeshSplit = null
		pendingMeshSplitBatch = null
		vm.scope.launch {
			try {
				if (vm._state.value.projectOpenGeneration != generation) return@launch
				if (vm._state.value.previewModel !== preview) {
					if (request != null) meshSplitQueue.addFirst(request)
				} else {
					applyMeshSplits(valid)
				}
			} catch (failure: Throwable) {
				if (failure is CancellationException) throw failure
				vm.setErrorMessage(workspaceFailureMessage(failure))
			} finally {
				meshSplitApplying = false
				activeMeshSplitRequest = null
				resumeMeshSplits()
			}
		}
	}

	private fun validSplitDecisions(decisions: List<PSD2LiveViewModel.LayerSplitDecision>) = decisions.filter { d ->
		d.names.size == d.offer.plan.components.size &&
			d.sides.size == d.names.size &&
			d.names.all { it.isNotBlank() } &&
			d.names.map(String::trim).distinct().size == d.names.size
	}

	private suspend fun applyMeshSplits(validDecisions: List<PSD2LiveViewModel.LayerSplitDecision>) {
		val workspace = requireNotNull(vm.workspaceBackend) { "Workspace is not ready" }
		val expected = requireNotNull(validDecisions.first().offer.expected) { "Partition offer has no captured workspace state" }
		require(validDecisions.all { it.offer.expected?.state == expected.state }) { "Partition offers belong to different states" }
		val port: WorkspaceSourcePort = workspace
		val requests = validDecisions.map { decision ->
			buildJsonObject {
				put("layer_id", decision.offer.layerId)
				put("names", JsonArray(decision.names.map { JsonPrimitive(it) }))
				put("sides", JsonArray(decision.sides.map { JsonPrimitive(it.name.lowercase()) }))
			}
		}
		withContext(Dispatchers.Default + WorkspaceExecution(expected.projectId, expected.state, MutationAuthor.USER)) {
			port.splitMeshComponents(requireNotNull(expected.state), requests)
		}
	}
}
