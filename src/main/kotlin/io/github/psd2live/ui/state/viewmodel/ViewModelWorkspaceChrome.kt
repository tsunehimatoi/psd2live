/**
 * Workspace dock chrome, canvas tab/camera management, logging, file drop routing, and layer/material import helpers for [PSD2LiveViewModel].
 */
package io.github.psd2live.ui.state

import io.github.psd2live.project.MutationAuthor
import io.github.psd2live.project.WorkspaceMutationResult
import io.github.psd2live.project.WorkspaceProjectSnapshot
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.document.MeshSettings
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.JsonPrimitive
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.views.sidebars
import io.github.psd2live.ui.EditHierarchyMode
import java.io.File
import java.nio.file.Files

/** Switches the history tree between the compact run view and the full per-node view. */
internal fun PSD2LiveViewModel.setHistoryCompressedImpl(compressed: Boolean) {
    updateState { if (it.historyCompressed == compressed) it else it.copy(historyCompressed = compressed) }
}

internal fun PSD2LiveViewModel.setHierarchyViewImpl(width: Float, collapsed: Boolean, search: String) {
    val clampedWidth = width.coerceIn(100f, 600f)
    updateState { current ->
        val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
            // The skeleton tab shares the hierarchy's dock, so the two collapse together.
            if (collapsed) { add("hierarchy"); add("skeleton") } else { remove("hierarchy"); remove("skeleton") }
        }
        val layoutChanged = current.hierarchyWidth != clampedWidth || current.activeWorkspace.hiddenModules != hidden
        val searchChanged = current.hierarchySearch != search
        if (!layoutChanged && !searchChanged) current
        else current.copy(
            hierarchyWidth = clampedWidth,
            hierarchySearch = search,
        ).updateActiveWorkspace { it.copy(hiddenModules = hidden) }
    }
}

internal fun PSD2LiveViewModel.setHierarchySearchImpl(search: String) {
    updateState {
        if (it.hierarchySearch == search) it
        else it.copy(hierarchySearch = search)
    }
}

internal fun PSD2LiveViewModel.setDrawOrderRulerWidthImpl(width: Float, min: Float, max: Float) {
    val clamped = width.coerceIn(min, max)
    updateState {
        if (it.drawOrderRulerWidth == clamped) it
        else it.copy(drawOrderRulerWidth = clamped)
    }
}

internal fun PSD2LiveViewModel.setInspectorCollapsedImpl(collapsed: Boolean) {
    updateState { current ->
        val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
            if (collapsed) addAll(INSPECTOR_DOCK_MODULES) else removeAll(INSPECTOR_DOCK_MODULES)
        }
        if (current.activeWorkspace.hiddenModules == hidden) current
        else current.updateActiveWorkspace { it.copy(hiddenModules = hidden) }
    }
}

internal fun PSD2LiveViewModel.requestSelectDockModuleImpl(moduleId: String) {
	updateState { it.copy(requestedDockModule = moduleId) }
}

internal fun PSD2LiveViewModel.clearDockModuleRequestImpl() {
	updateState {
		if (it.requestedDockModule == null) it else it.copy(requestedDockModule = null)
	}
}

internal fun PSD2LiveViewModel.pendingCameraKey(generation: Long, workspaceId: String, canvasId: String) = "$generation/$workspaceId/$canvasId"

/** The camera [canvasId] shows but has not yet written with [setCanvasView]. */
internal fun PSD2LiveViewModel.notePendingCanvasCameraImpl(generation: Long, workspaceId: String, canvasId: String, camera: TabCamera) {
    pendingCanvasCameras[pendingCameraKey(generation, workspaceId, canvasId)] = camera
}

/** Takes [workspaceId]'s unwritten cameras out of the pending map; [withPendingCameras] applies them. */
internal fun PSD2LiveViewModel.takePendingCameras(state: PSD2LiveState, workspaceId: String) : Map<String, TabCamera> {
    val prefix = "${state.projectOpenGeneration}/$workspaceId/"
    val taken = mutableMapOf<String, TabCamera>()
    val iterator = pendingCanvasCameras.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        if (entry.key.startsWith(prefix)) {
            taken[entry.key.removePrefix(prefix)] = entry.value
            iterator.remove()
        } else if (!entry.key.startsWith("${state.projectOpenGeneration}/")) iterator.remove()
    }
    return taken
}

internal fun PSD2LiveViewModel.setCanvasViewImpl(zoom: Float, x: Float, y: Float, canvasId: String, mode: CanvasMode?) {
    val snapshot = _state.value
    pendingCanvasCameras.remove(pendingCameraKey(snapshot.projectOpenGeneration, snapshot.activeWorkspace.id, canvasId))
    val camera = TabCamera(zoom, x, y)
    // Writing back the camera the canvas already has must not dirty the project or wake every panel.
    val unchanged = snapshot.activeWorkspace.canvases.firstOrNull { it.id == canvasId }
        ?.let { it.session(mode ?: it.mode).camera == camera } == true
    if (unchanged) return
    updateState { current ->
        if (current.activeWorkspace.canvases.none { it.id == canvasId }) current
        else current.updateActiveWorkspace { workspace ->
            workspace.copy(
                canvases = workspace.canvases.map { canvas ->
                    if (canvas.id == canvasId) canvas.updateSession(mode ?: canvas.mode) {
                        it.copy(camera = camera)
                    } else canvas
                },
            )
        }
    }
}

internal fun PSD2LiveViewModel.placeTextureTilesImpl(snapshot: TextureSnapshot, placed: Map<String, io.github.psd2live.application.atlas.WorkspaceAtlasTile>, refusal: String) : Boolean = atlasWorkspace.placeTextureTiles(snapshot, placed, refusal)

internal fun PSD2LiveViewModel.scaleTextureDensityImpl(snapshot: TextureSnapshot, layerIds: List<String>, factor: Float, origins: Map<String, Pair<Int, Int>>) = atlasWorkspace.scaleTextureDensity(snapshot, layerIds, factor, origins)

internal fun PSD2LiveViewModel.setAtlasConfigImpl(snapshot: TextureSnapshot, pageSize: Int?, maxPages: Int?, padding: Int?, bleedEdgeColors: Boolean?, rotationMode: io.github.psd2live.document.atlas.AtlasRotationMode?, compressUniformRegions: Boolean?, allowHollowNesting: Boolean?, shrinkTailPage: Boolean?) = atlasWorkspace.setAtlasConfig(
	snapshot = snapshot,
	pageSize = pageSize,
	maxPages = maxPages,
	padding = padding,
	bleedEdgeColors = bleedEdgeColors,
	rotationMode = rotationMode,
	compressUniformRegions = compressUniformRegions,
	allowHollowNesting = allowHollowNesting,
	shrinkTailPage = shrinkTailPage,
)

internal fun PSD2LiveViewModel.arrangeAtlasImpl(snapshot: TextureSnapshot, selection: List<String>, onlySelection: Boolean) = atlasWorkspace.arrangeAtlas(snapshot, selection, onlySelection)

internal fun PSD2LiveViewModel.saveAtlasPageImpl(snapshot: TextureSnapshot, page: Int, file: java.io.File) = atlasWorkspace.saveAtlasPage(snapshot, page, file)

// ---- Keyboard shortcuts & workspace tabs ([KeymapAndWorkspaceController]) ----

internal fun PSD2LiveViewModel.requestCanvasFocusImpl(canvasId: String) {
	focusCanvas(canvasId)
	updateState { it.copy(focusCanvasRequest = it.focusCanvasRequest + 1) }
}

/**
 * Switches [canvasId] between editing and preview. The camera goes along: both modes look at the
 * model through it, so a switch never moves the view. A camera the canvas holds but has not written
 * yet is taken first, in the same update.
 */
internal fun PSD2LiveViewModel.setCanvasModeImpl(canvasId: String, mode: CanvasMode) {
	val before = _state.value
	val switching = before.activeWorkspace.canvases.firstOrNull { it.id == canvasId }?.let { it.mode != mode } == true
	val pending = if (!switching) null else pendingCanvasCameras.remove(
		pendingCameraKey(before.projectOpenGeneration, before.activeWorkspace.id, canvasId))
	updateState { current ->
		val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
		if (canvas.mode == mode) current.updateActiveWorkspace { it.copy(activeCanvasId = canvasId) }
		else {
			val camera = pending ?: canvas.camera
			current.updateActiveWorkspace { workspace ->
				workspace.copy(
					activeCanvasId = canvasId,
					canvases = workspace.canvases.map { pane ->
						if (pane.id == canvasId) pane
							.updateSession(pane.mode) { it.copy(camera = camera) }
							.updateSession(mode) { it.copy(camera = camera) }
							.copy(mode = mode)
						else pane
					},
				)
			}
		}
	}
	if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
	if (!_state.value.previewLive) {
		pointerActive = false
		stopProcessMotion()
	}
}

/** Docks another canvas. [focus] makes it the one zoom shortcuts and the editor follow. */
internal fun PSD2LiveViewModel.addCanvasImpl(mode: CanvasMode, focus: Boolean) : String {
	leaveStartPage()
	val id = "canvas:${java.util.UUID.randomUUID()}"
	val pane = CanvasWindowState(id = id, mode = mode)
	updateState { current ->
		current.updateActiveWorkspace { workspace ->
			workspace.copy(
				canvases = workspace.canvases + pane,
				activeCanvasId = if (focus) id else workspace.activeCanvasId,
			)
		}
	}
	if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
	return id
}

internal fun PSD2LiveViewModel.closeCanvasImpl(canvasId: String) {
	val current = _state.value
	val workspace = current.activeWorkspace
	if (workspace.canvases.none { it.id == canvasId }) return
	if (workspace.canvases.size <= 1) {
		updateState { it.copy(statusText = tr("status.canvasLast")) }
		return
	}
	synchronized(canvasEditors) { canvasEditors[workspace.id to canvasId] }?.commitSkeletonDraft()
	updateState { state ->
		state.updateActiveWorkspace { ws ->
			val remaining = ws.canvases.filterNot { it.id == canvasId }
			ws.copy(
				canvases = remaining,
				activeCanvasId = if (ws.activeCanvasId == canvasId) remaining.first().id else ws.activeCanvasId,
				hiddenModules = ws.hiddenModules - canvasId,
			)
		}
	}
	synchronized(canvasEditors) { canvasEditors.remove(workspace.id to canvasId) }?.resetPaintSession()
	if (!_state.value.previewLive) {
		pointerActive = false
		stopProcessMotion()
	}
}

/**
 * Shows or hides one dock module in the active workspace.
 * Showing a module that is not in the layout asks the dock to place it.
 */
internal fun PSD2LiveViewModel.setModuleVisibleImpl(module: String, visible: Boolean) {
	if (visible) leaveStartPage()
	updateState { current ->
		current.updateActiveWorkspace { workspace ->
			val hidden = if (visible) workspace.hiddenModules - module else workspace.hiddenModules + module
			val place = if (visible) (workspace.placeModules + module).distinct() else workspace.placeModules
			workspace.copy(hiddenModules = hidden, placeModules = place)
		}
	}
	if (isCanvasModule(module) && !_state.value.previewLive) {
		pointerActive = false
		stopProcessMotion()
	}
}

/**
 * Hides the panels docked on [side] of the canvases, or shows them again. Hiding remembers which
 * were shown; showing brings those back, or else what the preset shows there, or else all of them.
 */
internal fun PSD2LiveViewModel.toggleSidebarImpl(side: SidebarSide) {
	val workspace = _state.value.activeWorkspace
	val modules = workspace.sidebars()[side] ?: return
	val shown = modules.filter { it !in workspace.hiddenModules }
	val next = if (shown.isNotEmpty()) {
		workspace.copy(
			hiddenModules = workspace.hiddenModules + modules,
			sidebarRestore = workspace.sidebarRestore + (side.name to shown.toSet()),
		)
	} else {
		val restore = workspace.sidebarRestore[side.name].orEmpty().intersect(modules.toSet())
			.ifEmpty { (modules - workspace.preset.hiddenModules).toSet() }
			.ifEmpty { modules.toSet() }
		workspace.copy(
			hiddenModules = workspace.hiddenModules - restore,
			sidebarRestore = workspace.sidebarRestore - side.name,
		)
	}
	updateState { current -> current.updateWorkspace(workspace.id) { next } }
}

internal fun PSD2LiveViewModel.setPlaceModulesImpl(modules: List<String>) {
	updateState { current ->
		if (current.activeWorkspace.placeModules == modules) current
		else current.updateActiveWorkspace { it.copy(placeModules = modules) }
	}
}

/** Remembers the dock tree. Called on a debounce from the dock, so it does not bump the edit version twice per pixel. */
internal fun PSD2LiveViewModel.setWorkspaceLayoutImpl(workspaceId: String, layoutJson: String) {
	updateState { current ->
		val workspace = current.workspaces.firstOrNull { it.id == workspaceId } ?: return@updateState current
		if (workspace.layoutJson == layoutJson) current
		else current.updateWorkspace(workspaceId) { it.copy(layoutJson = layoutJson) }
	}
}

/** Returns the active workspace to its preset's arrangement; its canvases are kept. */
internal fun PSD2LiveViewModel.resetWorkspaceArrangementImpl() {
	updateState { current ->
		current.updateActiveWorkspace {
			it.copy(layoutJson = null, placeModules = emptyList(), hiddenModules = it.preset.hiddenModules, sidebarRestore = emptyMap())
		}
	}
}

/** Focus an existing visible edit canvas without changing the workspace layout. */
internal fun PSD2LiveViewModel.ensureEditCanvasImpl() {
	val workspace = _state.value.activeWorkspace
	val existing = workspace.activeCanvas.takeIf { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
		?: workspace.canvases.firstOrNull { it.mode == CanvasMode.EDIT && it.id !in workspace.hiddenModules }
	if (existing != null) focusCanvas(existing.id)
}

/** Makes sure a preview canvas is on screen. [focus] selects it. */
internal fun PSD2LiveViewModel.ensurePreviewCanvasImpl(focus: Boolean) {
	val workspace = _state.value.activeWorkspace
	val existing = workspace.canvases.firstOrNull { it.mode == CanvasMode.PREVIEW }
	if (existing != null) {
		if (existing.id in workspace.hiddenModules) setModuleVisible(existing.id, true)
		if (focus) focusCanvas(existing.id)
		ensureSdkSessionLoaded()
	} else {
		addCanvas(CanvasMode.PREVIEW, focus = focus)
	}
}

/**
 * Shows a canvas of [mode] and focuses it. A hidden canvas is reused before a new one is added,
 * switching its mode when none has [mode], so a blank workspace does not keep an unused canvas.
 */
internal fun PSD2LiveViewModel.showCanvasImpl(mode: CanvasMode) {
	val workspace = _state.value.activeWorkspace
	val hidden = workspace.canvases.filter { it.id in workspace.hiddenModules }
	val canvas = workspace.canvases.firstOrNull { it.mode == mode && it.id !in workspace.hiddenModules }
		?: hidden.firstOrNull { it.mode == mode }
		?: hidden.firstOrNull()
		?: run {
			addCanvas(mode)
			return
		}
	if (canvas.id in workspace.hiddenModules) setModuleVisible(canvas.id, true)
	if (canvas.mode != mode) setCanvasMode(canvas.id, mode) else focusCanvas(canvas.id)
	if (mode == CanvasMode.PREVIEW) ensureSdkSessionLoaded()
}

internal fun PSD2LiveViewModel.canvasTitleImpl(canvas: CanvasWindowState, workspace: EditorWorkspace) : String {
	val index = workspace.canvases.indexOfFirst { it.id == canvas.id }
	val mode = tr(if (canvas.mode == CanvasMode.EDIT) "tab.edit" else "tab.preview")
	val base = tr("dock.canvas")
	return if (workspace.canvases.size > 1 && index >= 0) "$base ${index + 1} · $mode" else "$base · $mode"
}

/** Applies view toggles to one canvas. Defaults to the canvas the editor is following. */
internal fun PSD2LiveViewModel.setCanvasViewOptionsImpl(canvasId: String, options: TabViewOptions, mode: CanvasMode?) {
	val normalized = options.normalized()
	updateState { current ->
		val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
		val targetMode = mode ?: canvas.mode
		if (canvas.session(targetMode).view == normalized) current
		else current.updateCanvas(canvasId) { it.updateSession(targetMode) { session -> session.copy(view = normalized) } }
	}
}

/**
 * Swaps the edit session's display toggles to [mode]'s own set. Each hierarchy mode remembers
 * what the user left it with; a mode's preset only seeds its first visit.
 */
internal fun PSD2LiveViewModel.switchHierarchyModeViewImpl(mode: EditHierarchyMode, canvasId: String, workspaceId: String) {
    // Re-entering the mode the view already belongs to is common (a mode menu pick, a tutorial step); skip the update.
    val session = _state.value.workspaces.firstOrNull { it.id == workspaceId }
        ?.canvases?.firstOrNull { it.id == canvasId }?.editSession ?: return
    if (session.withHierarchyView(mode) == session) return
    updateState { current ->
        current.updateWorkspace(workspaceId) { workspace ->
            workspace.copy(canvases = workspace.canvases.map {
                if (it.id == canvasId) it.updateSession(CanvasMode.EDIT) { session ->
                    session.withHierarchyView(mode)
                } else it
            })
        }
    }
}

/** Rewrites one canvas's edit-session display toggles and returns what they were before. */
internal fun PSD2LiveViewModel.updateEditViewOptionsImpl(canvasId: String, workspaceId: String, transform: (TabViewOptions) -> TabViewOptions) : TabViewOptions? {
	var before: TabViewOptions? = null
	updateState { current ->
		current.updateWorkspace(workspaceId) { workspace ->
			workspace.copy(canvases = workspace.canvases.map {
				if (it.id == canvasId) it.updateSession(CanvasMode.EDIT) { session ->
					before = session.view
					session.copy(view = transform(session.view).normalized())
				} else it
			})
		}
	}
	return before
}

/** Restores one canvas's display options to the defaults for its mode. */
internal fun PSD2LiveViewModel.resetCanvasViewOptionsImpl(canvasId: String, mode: CanvasMode?) {
	updateState { current ->
		val canvas = current.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return@updateState current
		val targetMode = mode ?: canvas.mode
		val defaults = targetMode.defaultViewOptions()
		if (canvas.session(targetMode).view == defaults) current
		else current.updateCanvas(canvasId) { it.updateSession(targetMode) { session -> session.copy(view = defaults) } }
	}
}

internal fun PSD2LiveViewModel.addLogImpl(message: String, level: LogLevel, source: LogSource, tag: String, imageBytes: ByteArray?, imageLabel: String?, detail: String?) {
	val entry = AppLogEntry(
		source = source,
		level = level,
		tag = tag,
		message = message,
		detail = detail,
		imageBytes = imageBytes,
		imageLabel = imageLabel,
	)
	addLog(listOf(entry))
}

/** Logs the MCP endpoint starting, stopping and failing, from the state it is in now on. */
internal fun PSD2LiveViewModel.watchAgentMcpImpl(status: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.agent.AgentMcpStatus>) {
	scope.launch {
		var last: io.github.psd2live.agent.AgentMcpStatus? = null
		status.collect { next ->
			val previous = last
			last = next
			when (next) {
				is io.github.psd2live.agent.AgentMcpStatus.Running -> {
					instanceRegistry?.updateMcp(next.connection.endpoint, next.connection.profile.key)
					addLog(tr("log.ai.running", next.connection.endpoint, next.connection.profile.key),
						level = LogLevel.SUCCESS, source = LogSource.MCP_SERVER, tag = "Server")
				}
				is io.github.psd2live.agent.AgentMcpStatus.Failed -> {
					instanceRegistry?.updateMcp(null, null)
					addLog(tr("log.ai.failed", next.message),
						level = LogLevel.ERROR, source = LogSource.MCP_SERVER, tag = "Server")
				}
				io.github.psd2live.agent.AgentMcpStatus.Stopped -> {
					instanceRegistry?.updateMcp(null, null)
					if (previous != null) addLog(tr("log.ai.stopped"),
						level = LogLevel.WARNING, source = LogSource.MCP_SERVER, tag = "Server")
				}
			}
		}
	}
}

internal fun PSD2LiveViewModel.addLogImpl(entries: List<AppLogEntry>) {
	if (entries.isEmpty()) return
	updateState { current ->
		current.copy(logEntries = current.logEntries.appendingLog(entries))
	}
}

internal fun PSD2LiveViewModel.clearLogsImpl() {
	updateState { it.copy(logEntries = emptyList()) }
}

internal fun PSD2LiveViewModel.setLogPanelExpandedImpl(expanded: Boolean) {
	updateState { current ->
		val hidden = current.activeWorkspace.hiddenModules.toMutableSet().apply {
			if (expanded) remove("log") else add("log")
		}
		if (current.activeWorkspace.hiddenModules == hidden) current
		else current.updateActiveWorkspace { it.copy(hiddenModules = hidden) }
	}
}

internal fun PSD2LiveViewModel.setLogPanelHeightImpl(height: Float) {
	val clamped = height.coerceIn(80f, 450f)
	updateState {
		if (it.logPanelHeight == clamped) it else it.copy(logPanelHeight = clamped)
	}
}

internal fun PSD2LiveViewModel.openLightboxImpl(imageBytes: ByteArray, title: String?) {
	updateState { it.copy(lightboxImage = imageBytes, lightboxTitle = title) }
}

internal fun PSD2LiveViewModel.closeLightboxImpl() {
	updateState { it.copy(lightboxImage = null, lightboxTitle = null) }
}

internal fun PSD2LiveViewModel.selectOnCanvas(workspaceId: String, canvasId: String, mode: CanvasMode, layerId: String?) =
	sceneHierarchy.selectOnCanvas(workspaceId, canvasId, mode, layerId)

internal fun PSD2LiveViewModel.editCanvasVisibility(intent: io.github.psd2live.application.CanvasVisibilityIntent) = sceneHierarchy.editCanvasVisibility(intent)

internal fun PSD2LiveViewModel.revealCanvasLayers(state: String?, workspaceId: String, canvasId: String, layerIds: Collection<String>) : String? =
	sceneHierarchy.revealCanvasLayers(state, workspaceId, canvasId, layerIds)

internal fun PSD2LiveViewModel.applyCanvasVisibility(
	expected: PSD2LiveState,
	address: io.github.psd2live.application.CanvasAddress,
	value: io.github.psd2live.application.CanvasVisibility,
	changed: Boolean,
) = sceneHierarchy.applyCanvasVisibility(expected, address, value, changed)

internal fun PSD2LiveViewModel.meshSettingFields(settings: MeshSettings) = kotlinx.serialization.json.buildJsonObject {
    put("outerMargin", settings.outerMargin); put("edgeMode", settings.edgeMode.name); put("edgeWidth", settings.edgeWidth)
    put("maxEdgeDistance", settings.maxEdgeDistance); put("interiorDensity", settings.interiorDensity)
    put("fillAlgorithm", settings.fillAlgorithm.name); put("suppressBoundaryDiagonals", settings.suppressBoundaryDiagonals)
    put("fillParameters", io.github.psd2live.document.settings.WorkspaceSettingsCodec.encodeFillParameters(settings.fillParameters))
    put("wrap", settings.wrap)
    settings.alphaCoverage?.let { put("alphaCoverage", it) }
    settings.alphaThreshold?.let { put("alphaThreshold", it) }
}

internal fun PSD2LiveViewModel.runWorkspaceCommand(after: suspend () -> Unit = {}, onFinished: () -> Unit = {}, action: suspend (String) -> WorkspaceMutationResult) {
    // The command would act on a state the running edit is about to replace; say so rather than drop it.
    if (_state.value.workspaceEditBusy) { onFinished(); setErrorMessage(tr("error.workspaceCommandBusy")); return }
    flushEditorFields()
    val workspace = requireNotNull(workspaceBackend)
    val expected = workspace.snapshot()
    updateState { it.copy(canvasEditBusy = true, errorMessage = null) }
    scope.launch {
        try {
            val settled = workspace.settleEditorDrafts(requireNotNull(expected.projectId), expected.state)
            withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(expected.projectId, settled, MutationAuthor.USER)) {
                action(settled)
            }
            after()
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            updateState { it.copy(errorMessage = failure.message) }
        } finally { onFinished(); updateState { it.copy(canvasEditBusy = false) } }
    }
}

internal fun PSD2LiveViewModel.openedName(action: io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction) : String = when (action) {
	is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenProject -> action.file.name
	is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenPsd -> action.file.name
	is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenCmo3 -> action.file.name
	is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.SetOutputDir -> tr("drop.intent.outputDir", action.dir.name)
	is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.Unsupported -> ""
}

/** What the pointer says where no target takes the files. */
internal fun PSD2LiveViewModel.fileDropHint(carried: CarriedFiles) : String? = when {
	carried.unknown -> null
	carried.material != null -> tr("drop.hint.material")
	carried.rasters.isNotEmpty() && _state.value.previewModel == null -> tr("error.importLayerBusy")
	carried.rasters.isNotEmpty() || carried.materials -> tr("drop.hint.target")
	else -> tr("drop.hint.unsupported")
}

/** Files dropped from the system at window pixel ([x], [y]): whatever the target there does with them. */
internal fun PSD2LiveViewModel.dropFilesImpl(files: List<java.io.File>, x: Float?, y: Float?) {
	val carried = CarriedFiles(files)
	perform(carried, fileDrops.drop(carried, x, y))
}

/** What a drop of [carried] does at its target ([intent]; null: nothing, with a hint). Files and materials alike. */
internal fun PSD2LiveViewModel.perform(carried: CarriedFiles, intent: FileDropIntent?) {
	val material = carried.material
	when (intent) {
		null -> fileDropHint(carried)?.let(::setStatusText)
		is FileDropIntent.Open -> openDropped(intent.action)
		is FileDropIntent.ImportMaterials -> importMaterials(carried.files.map { it.toPath() }, intent.folderId)
		is FileDropIntent.InsertLayers -> if (material != null) materials.placeMaterialInHierarchy(material.id, intent.insertion)
			else importLayersFromFiles(carried.rasters, intent.insertion)
		is FileDropIntent.PlaceOnCanvas -> if (material != null) placeMaterial(material.id, intent.centre.first, intent.centre.second, reference = false)
			else importLayersFromFiles(carried.rasters, io.github.psd2live.application.ImageLayerInsertion(centre = intent.centre))
		is FileDropIntent.SetReference -> when {
			// In the layer stack it is in the model: a layer kept as reference.
			intent.mode == ReferenceMode.LAYER && material != null -> placeMaterial(material.id, reference = true)
			intent.mode == ReferenceMode.LAYER -> importLayersFromFiles(carried.rasters.take(1), io.github.psd2live.application.ImageLayerInsertion(), asReference = true)
			material != null -> setLayoutReference(material.id, under = intent.mode == ReferenceMode.BACKGROUND)
			else -> importMaterials(carried.rasters.take(1).map { it.toPath() }, null, asReference = true, under = intent.mode == ReferenceMode.BACKGROUND)
		}
		is FileDropIntent.ReplaceImage -> if (material != null) replaceLayerWithMaterial(intent.layerId, material.id) else carried.rasters.firstOrNull()?.let { file ->
			val options = _state.value.textureWorkspace
			atlasWorkspace.queueTextureEdits(listOf(io.github.psd2live.application.atlas.WorkspaceTextureEdit.ReplaceImage(intent.layerId,
				io.github.psd2live.application.atlas.WorkspaceTextureImage.File(file.toPath().toAbsolutePath()), options.replaceFit, options.replaceRebuildMesh)))
		}
		is FileDropIntent.Refuse -> Unit
	}
}

/** Opens what dropped files stand for: a project, a PSD or layout, a CMO3, or the output folder. */
internal fun PSD2LiveViewModel.openDropped(action: io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction) {
	when (action) {
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenProject -> openProject(action.file.toPath())
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenPsd -> {
			if (action.file.extension.equals("psd", true)) openPsdGuide(action.file.toPath(), action.outputDir?.toPath())
			else withSavedChanges {
				action.outputDir?.let { setOutputPath(it.absolutePath) }
				setInputPath(action.file.absolutePath)
				analyze(discardUnsaved = true)
			}
		}
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.OpenCmo3 ->
			importCmo3(action.file.toPath(), io.github.psd2live.core.import.Cmo3ImportMode.NEW)
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.SetOutputDir -> {
			setOutputPath(action.dir.absolutePath)
			setStatusText(tr("status.outputDirSet", action.dir.name))
		}
		is io.github.psd2live.ui.utils.DesktopDropTarget.DroppedAction.Unsupported -> setErrorMessage(action.message)
	}
}

/**
 * Imports transparent rasters as layers where [insertion] puts them, each with its mesh, and selects
 * the last one for the transform tool.
 */
internal suspend fun PSD2LiveViewModel.importImagesNow(files: List<java.io.File>, insertion: io.github.psd2live.application.ImageLayerInsertion,
                                     expected: WorkspaceProjectSnapshot) : WorkspaceMutationResult {
    val workspace = requireNotNull(workspaceBackend) { "Project workspace unavailable" }
    val port: io.github.psd2live.application.WorkspaceSourcePort = workspace
    return withContext(Dispatchers.Default + io.github.psd2live.application.WorkspaceExecution(
        expected.projectId, expected.state, MutationAuthor.USER)) {
        port.importImages(requireNotNull(expected.state), files.map { it.toPath().toAbsolutePath().normalize() }, insertion)
    }
}

internal fun PSD2LiveViewModel.importLayersFromFilesImpl(files: List<java.io.File>, insertion: io.github.psd2live.application.ImageLayerInsertion, asReference: Boolean) {
    if (files.isEmpty()) return
    val current = _state.value
    val expected = workspaceBackend?.snapshot()
    if (current.previewModel == null || current.isBusy || expected?.loaded != true) {
        setStatusText(tr("error.importLayerBusy"))
        return
    }
    val workspaceId = current.activeWorkspace.id
    val canvasId = current.activeCanvas.id
    scope.launch {
        try {
            updateState { it.copy(statusText = tr("status.importingLayers", files.size)) }
            val result = importImagesNow(files, insertion.copy(reference = asReference), expected)
            // The import is committed with its meshes: select the last image in object mode, where the transform
            // handles move, scale and rotate it like any mesh (undo removes the import).
            if (workspaceBackend?.snapshot()?.state != result.state || _state.value.activeWorkspace.id != workspaceId) return@launch
            val ids = result.affectedLayerIds
            val placeId = ids.lastOrNull() ?: return@launch
            val revealed = revealCanvasLayers(result.state, workspaceId, canvasId, ids)
            if (workspaceBackend?.snapshot()?.state != revealed || _state.value.activeWorkspace.id != workspaceId) return@launch
            if (_state.value.activeCanvas.id == canvasId && _state.value.activeCanvas.mode != CanvasMode.EDIT) setCanvasMode(canvasId, CanvasMode.EDIT)
            canvasEditorFor(canvasId).selectImportedLayer(placeId)
            selectOnCanvas(workspaceId, canvasId, CanvasMode.EDIT, placeId)
            if (!asReference) offerImportMeshSplit(ids)
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            setErrorMessage(failure.message ?: tr("error.importLayerFailed"))
        }
    }
}

// ---- Layout: materials, placement and generation (the same document edits MCP makes) ----

internal fun PSD2LiveViewModel.selectReferenceImpl(id: String?, canvasId: String, workspaceId: String) {
	updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
		it.copy(selectedReferenceId = id, selectedLayerId = null, selectedLayerIds = emptySet(), selectedDeformerId = null)
	}
	sceneHierarchy.clearSelectionAnchor()
}

/** Computes a live [AssetReferenceGraph] from the authoritative document and evaluated preview model. */
internal fun PSD2LiveViewModel.assetReferenceGraphImpl(state: PSD2LiveState) : io.github.psd2live.application.asset.AssetReferenceGraph? {
	val doc = (workspaceBackend as? DesktopWorkspace)?.host?.runtime?.state?.value?.capture?.document
		?: state.analysis?.source?.let { WorkspaceStateCodec.document(state) }
		?: return null
	return io.github.psd2live.application.asset.AssetReferenceGraph.build(doc, state.previewModel)
}

internal fun PSD2LiveViewModel.layoutEdit(summary: String, operation: String, request: kotlinx.serialization.json.JsonObject) = materials.layoutEdit(summary, operation, request)

/** Opens the material picker and adds the chosen file as a reference image. */
internal fun PSD2LiveViewModel.addReferenceImageImpl() {
	val files = io.github.psd2live.ui.utils.NativeFilePicker.chooseMaterialFiles()
	if (files.isNotEmpty()) importMaterials(files.take(1).map { it.toPath() }, null, asReference = true)
}

internal suspend fun PSD2LiveViewModel.compareHdImpl(id: String, scale: Int, origin: Pair<Int, Int>?, pose: Map<ParameterId, Float>) =
	requireNotNull(workspaceBackend).captureObservation().observeAuthoring(buildJsonObject {
		put("kind", "hd"); put("layer_id", id); put("scale", scale)
		origin?.let { putJsonArray("origin") { add(JsonPrimitive(it.first)); add(JsonPrimitive(it.second)) } }
		putJsonObject("parameters") { pose.forEach { (parameter, value) -> put(parameter.raw, value) } }
	})

internal fun PSD2LiveViewModel.splitSvgMaterialImpl(id: String?, layerId: String?, groups: List<io.github.psd2live.application.WorkspaceVectorSplit.SvgPartSummary>, density: Float, placeLayers: Boolean) = materials.splitSvgMaterial(id, layerId, groups, density, placeLayers)

internal fun PSD2LiveViewModel.requestSvgResolutionImpl(materialId: String) {
	updateState { it.copy(svgResolutionMaterialId = materialId) }
}

internal fun PSD2LiveViewModel.dismissSvgResolutionImpl() {
	updateState { it.copy(svgResolutionMaterialId = null) }
}

internal fun PSD2LiveViewModel.requestSvgSplitImpl(materialId: String, layerId: String?) {
	updateState { it.copy(svgSplitRequest = SvgSplitRequest(materialId = materialId, layerId = layerId)) }
}

internal fun PSD2LiveViewModel.dismissSvgSplitImpl() {
	updateState { it.copy(svgSplitRequest = null) }
}

internal fun PSD2LiveViewModel.openTextureEnhanceImpl(enhanceScope: io.github.psd2live.application.assetbridge.EnhanceScope) = assetLibrary.openTextureEnhance(enhanceScope)

internal fun PSD2LiveViewModel.commitArtMeshSplitImpl(layerId: String, curves: List<io.github.psd2live.core.SplitCutCurve>, names: List<String>, rebuildMode: io.github.psd2live.core.SplitMeshRebuildMode, onCommitted: () -> Unit = {},) = assetLibrary.commitArtMeshSplit(layerId, curves, names, rebuildMode, onCommitted)

// ---- Draw order, hit areas, colliders, dynamic surfaces & classification ([SceneHierarchyController]) ----

internal fun PSD2LiveViewModel.previewHitTestImpl(model: RigPreviewModel, geometry: io.github.psd2live.rig.model.RigDeformedGeometry, worldX: Float, worldY: Float) : io.github.psd2live.document.RigHitArea? = sceneHierarchy.previewHitTest(model, geometry, worldX, worldY)

internal fun PSD2LiveViewModel.updateCanvasPresentationImpl(
	workspaceId: String,
	canvasId: String,
	mode: CanvasMode?,
	transform: (PSD2LiveState) -> PSD2LiveState,
) {
	updateState { current ->
		val canvas = current.workspaces.firstOrNull { it.id == workspaceId }
			?.canvases?.firstOrNull { it.id == canvasId } ?: return@updateState current
		val targetMode = mode ?: canvas.mode
		val projected = current.forCanvas(canvasId, workspaceId, targetMode)
		val transformed = transform(projected).reconcileSelection(projected)
		val shared = WorkspacePose.capture(transformed)
		val presentation = CanvasPresentation.capture(transformed)
		if (presentation == canvas.session(targetMode).presentation && shared == current.activeWorkspace.pose) return@updateState current
		current.updateWorkspace(workspaceId) { workspace ->
			workspace.copy(canvases = workspace.canvases.map {
				if (it.id == canvasId) it.updateSession(targetMode) { session ->
					session.copy(presentation = presentation)
				} else it
			}).withPose(shared)
		}
	}
}
