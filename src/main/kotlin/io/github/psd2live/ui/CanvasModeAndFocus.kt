package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.*
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.*
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import kotlin.math.*

internal fun CanvasEditor.selectLayerImpl(id: String?) {
	if (id != null && viewModel.tryApplyClipMaskPick(id)) return
    endTemporaryWarp()
    viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
        it.copy(
            selectedReferenceId = null,
            selectedLayerId = id,
            selectedLayerIds = if (id == null) emptySet() else objects.takeIf { id in it } ?: setOf(id),
            selectedDeformerId = if (id != null) null else it.selectedDeformerId,
        )
    }
    viewModel.noteSelectionAnchor(id)
    ensureValidElementFocus()
}

internal fun CanvasEditor.selectDeformer(id: String?) {
    endTemporaryWarp()
    viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) {
        it.copy(selectedDeformerId = id, selectedLayerId = if (id != null) null else it.selectedLayerId,
            selectedLayerIds = if (id != null) emptySet() else it.selectedLayerIds)
    }
    ensureValidElementFocus()
}

internal fun CanvasEditor.enterElementFocusImpl() : Boolean {
    if (!isRigMode) return false
    val t = target() ?: return false
    if (t.kind != "mesh" && t.kind != "warp") return false
    if (focusLevel == CanvasFocusLevel.ELEMENT) return true
    dismissPickMenu()
    focusLevel = CanvasFocusLevel.ELEMENT
    hoveredPick = null
    isHoveringObject = false
    setHoveredItem(null, null)
    notifyOverlayDraw()
    return true
}

internal fun CanvasEditor.exitElementFocusImpl() : Boolean {
    if (focusLevel == CanvasFocusLevel.OBJECT) return false
    focusLevel = CanvasFocusLevel.OBJECT
    selection = emptyMap()
    selectedEdges = emptySet()
    selectedFaces = emptySet()
    activePath = null
    pathPoint = -1
    pathDragging = false
    frameAngle = 0f
    transformAnchor = null
    clearHover()
    notifyOverlayDraw()
    return true
}

/**
 * Invariant guard: [focusLevel] must never stay stuck in [CanvasFocusLevel.ELEMENT] when the
 * selected target is null, non-editable (no model / generating / analyzing), a skeleton,
 * a rotation deformer, or outside Rig mode.
 *
 * Transient busy states (such as committing a parameter scrub/switch or an async edit) must
 * never kick the user out of Element Focus.
 */
internal fun CanvasEditor.ensureValidElementFocusImpl() : Boolean {
    if (focusLevel != CanvasFocusLevel.ELEMENT) return false
    if (!isRigMode || skeletonSelected || editSource == null || state.isGenerating || state.isAnalyzing) {
        return exitElementFocus()
    }
    val t = target()
    if (t == null || (t.kind != "mesh" && t.kind != "warp")) {
        return exitElementFocus()
    }
    return false
}

/**
 * Tab toggle: in DEFORM mode toggles Object Focus <-> Element Focus on the selected object;
 * from non-default modes returns cleanly to DEFORM Object Focus.
 */
internal fun CanvasEditor.toggleFocusLevelImpl() : Boolean {
    if (busy) return false
    dismissPickMenu()
    if (!isRigMode) {
        setHierarchyMode(EditHierarchyMode.DEFORM)
        return true
    }
    return if (inElementFocus) {
        exitElementFocus()
    } else {
        enterElementFocus()
    }
}

internal fun CanvasEditor.clearTransientFeedbackImpl() {
    transientFeedback = null
}

internal fun CanvasEditor.showTransientFeedback(text: String, screenPos: Offset? = null, nowMs: Long = System.currentTimeMillis()) {
    transientFeedback = CanvasTransientFeedback(text = text, screenPos = screenPos, timestampMs = nowMs)
}

internal fun CanvasEditor.onSpringLoadedKeyDownImpl(action: ShortcutAction, nowMs: Long) : Boolean {
    val targetTool = SPRING_LOADED_ACTIONS[action] ?: return false
    if (busy) return false
    val latched = springLatch.onKeyDown(action, tool, targetTool, nowMs)
    if (latched) {
        pendingSpringRestoreTool = null
        activateTool(targetTool)
        return true
    }
    return false
}

internal fun CanvasEditor.onSpringLoadedKeyUpImpl(action: ShortcutAction, nowMs: Long) : Boolean {
    val restore = springLatch.onKeyUp(action, nowMs) ?: return false
    if (inGesture) {
        pendingSpringRestoreTool = restore
    } else {
        activateTool(restore)
    }
    return true
}

internal fun CanvasEditor.clearSpringLatchImpl() {
    springLatch.clear()
    pendingSpringRestoreTool = null
}

/**
 * 5-stage deterministic Escape chain:
 * 1) Cancel active pick menu / drag / path / knife / placement / swing / tempWarp / session
 * 2) Clear vertex selection in Element Focus (or Rest Edit mode)
 * 3) Exit Element Focus back to Object Focus
 * 4) Exit non-default mode (EDIT / SIMULATE / SKELETON / PAINT) back to DEFORM
 * 5) Clear object selection
 */
internal fun CanvasEditor.handleEscapeImpl() : EscapeStage {
    if (busy) return EscapeStage.NONE
    // Stage 1: active pick menu, session, or live gesture
    if (pickMenu != null) {
        dismissPickMenu()
        return EscapeStage.CANCEL_GESTURE
    }
    if (viewModel.swingSession != null) {
        viewModel.endSwing()
        return EscapeStage.CANCEL_GESTURE
    }
    if (tool == CanvasTool.INTERIOR && cancelInterior()) return EscapeStage.CANCEL_GESTURE
    if (tool == CanvasTool.FEATURE && cancelFeature()) return EscapeStage.CANCEL_GESTURE
    if (tool == CanvasTool.SIM_OBSTACLE && cancelSimObstacle()) return EscapeStage.CANCEL_GESTURE
    if (tool == CanvasTool.SIM_COLLISION_PAINT && cancelSimCollisionPaint()) return EscapeStage.CANCEL_GESTURE
    if (tool == CanvasTool.SIM_TEXTURE_DIRECTION && cancelSimTextureDirection()) return EscapeStage.CANCEL_GESTURE
    if (placement != null) {
        cancelPlacement()
        return EscapeStage.CANCEL_GESTURE
    }
    if (hasActiveInflatePin) {
        cancelInflatePin()
        return EscapeStage.CANCEL_GESTURE
    }
    if (tool == CanvasTool.MESH_POINT && (meshAddChainVertex != null || meshAddDragStartVertex != null)) {
        meshAddChainVertex = null
        meshAddChainDrawableId = null
        meshAddDragStartVertex = null
        meshAddDragCurrent = null
        meshAddPreviewBlocked = false
        notifyOverlayDraw()
        return EscapeStage.CANCEL_GESTURE
    }
    val hasActiveDraftOrGesture = inGesture || adjustingBrush || drawingPath ||
        draft.isNotEmpty() || knifeDraft.isNotEmpty() || marquee.isNotEmpty() ||
        poseDrag != null || paintTransform != null || paintSelectDraft.isNotEmpty() ||
        splitDragState != null || (splitSession?.drawingCurve == true) || deferredMode != null
    if (hasActiveDraftOrGesture) {
        deferredMode = null
        cancel()
        return EscapeStage.CANCEL_GESTURE
    }
    if (drawsTransformBox && transformCage?.isModified == true) {
        resetTransformCage()
        return EscapeStage.CANCEL_GESTURE
    }
    // Stage 2: clear vertex / edge / face / path selection in Element Focus or Edit mode
    val hasElementSelection = selection.values.any { it.isNotEmpty() } ||
        selectedEdges.isNotEmpty() || selectedFaces.isNotEmpty() || activePath != null
    if ((inElementFocus || hierarchyMode == EditHierarchyMode.EDIT) && hasElementSelection) {
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
        activePath = null
        pathPoint = -1
        pathDragging = false
        frameAngle = 0f
        transformAnchor = null
        notifyOverlayDraw()
        return EscapeStage.CLEAR_VERTICES
    }
    // Stage 3: exit Element Focus back to Object Focus
    if (inElementFocus) {
        exitElementFocus()
        return EscapeStage.EXIT_ELEMENT_FOCUS
    }
    // Stage 4: exit non-default mode back to DEFORM
    if (!isRigMode) {
        setHierarchyMode(EditHierarchyMode.DEFORM)
        return EscapeStage.EXIT_TO_DEFORM
    }
    // Stage 5: clear object selection
    if (objects.isNotEmpty() || state.selectedLayerId != null || state.selectedDeformerId != null || skeletonSelected) {
        deselectSkeleton()
        selection = emptyMap()
        selectedEdges = emptySet()
        selectedFaces = emptySet()
        objects = emptySet()
        selectLayer(null)
        selectDeformer(null)
        frameAngle = 0f
        transformAnchor = null
        notifyOverlayDraw()
        return EscapeStage.CLEAR_OBJECTS
    }
    return EscapeStage.NONE
}

/**
 * Selection count, tool gesture shortcuts, waiting prompts and submit errors for the app status bar.
 * A waiting mode's prompt is read from the request itself rather than from [error], which any tool
 * press clears: the request stands until a pick answers it, and so has to the line asking for one.
 */
internal fun CanvasEditor.statusBarMessageImpl(selectedLayerId: String?, selectedDeformerId: String?) : CanvasStatusMessage {
    val waiting = deferredModePrompt
    error?.let { return CanvasStatusMessage(it, CanvasStatusTone.ERROR) }
    waiting?.let { return CanvasStatusMessage(it, CanvasStatusTone.WARNING) }
    if (busy) return CanvasStatusMessage(tr("editor.saving"), CanvasStatusTone.NORMAL)
    // Status bar is always composed; model may still be absent before any PSD is loaded. The document's puppet, not
    // the drag's preview: the hint depends only on what is selected, and reading the preview recomposes every frame.
    val source = editSource
    val target = source?.let { target(it, selectedLayerId, selectedDeformerId) }
    val hintKey = when {
        tool == CanvasTool.MESH_POINT -> "editor.meshPointHint"
        tool == CanvasTool.MESH_DELETE -> if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) "editor.meshDelete.eraserHint" else "editor.meshDelete.clickHint"
        tool == CanvasTool.MESH_KNIFE -> "editor.knifeGestureHint"
        tool == CanvasTool.ARTMESH_SPLIT -> if (splitSession?.selectedCurve == null) "editor.split.drawHint" else "editor.split.hint"
        tool == CanvasTool.SUBDIVIDE -> "editor.subdivideHint"
        tool == CanvasTool.SELECT && target?.kind == "rotation" -> "editor.rotationGestureHint"
        tool == CanvasTool.CREATE_DEFORM_PATH -> "editor.pathHint"
        tool == CanvasTool.INFLATE -> if (inflateMode == InflateMode.BRUSH && isRigMode) "editor.brush.switchTargetHint" else "editor.inflateHint"
        tool in DEFORM_BRUSH_TOOLS && isRigMode -> "editor.brush.switchTargetHint"
        tool == CanvasTool.WEIGHT_PAINT -> "editor.weightHint"
        tool == CanvasTool.WEIGHT_GRADIENT -> "editor.weightGradientHint"
        tool == CanvasTool.SKELETON_EDIT -> skeletonEditSubTool.hintKey
        tool == CanvasTool.PAINT_TRANSFORM -> if (paintTransform == null) "editor.paintTransform.start" else "editor.paintTransform.hint"
        hierarchyMode == EditHierarchyMode.PAINT -> "editor.paintHint"
        hierarchyMode == EditHierarchyMode.SELECT && tool == CanvasTool.SELECT -> "editor.objectHint"
        hierarchyMode == EditHierarchyMode.EDIT && tool == CanvasTool.SELECT &&
            target?.kind == "mesh" &&
            source.deformPaths.any { it.drawableId.raw == target.id && it.editLevel == pathLevel } ->
            "editor.pathBindHint"
        // drawsTransformBox reads model via target(); only evaluate once a puppet exists.
        tool == CanvasTool.TRANSFORM -> "editor.transformHint"
        tool == CanvasTool.CREATE_WARP -> if (placement != null) "editor.placementDragHint" else "editor.createWarpHint"
        tool == CanvasTool.CREATE_ROTATION -> if (placement != null) "editor.placementRotationHint" else "editor.createRotationHint"
        else -> "editor.hint"
    }
    val glueCount = if (tool == CanvasTool.GLUE) glueMeshCount() else -1
    val hint = when {
        tool == CanvasTool.INTERIOR -> interiorTool.hint()
        tool == CanvasTool.FEATURE -> featureTool.hint()
        tool == CanvasTool.SIM_OBSTACLE -> simObstacleTool.hint()
        tool == CanvasTool.SIM_COLLISION_PAINT -> simCollisionPaintTool.hint()
        tool == CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.hint()
        tool == CanvasTool.GLUE && glueCount == 2 -> tr("editor.glueReadyHint")
        tool == CanvasTool.GLUE -> tr("editor.glueNeedTwo", glueCount)
        else -> tr(hintKey)
    }.let { expandShortcutMarkup(it, state.keymap) }
    val text = tr("editor.selectionCount", objects.size, vertices.size) + "   ·   " + hint
    val tone = if (tool == CanvasTool.GLUE && glueCount != 2) CanvasStatusTone.WARNING else CanvasStatusTone.NORMAL
    return CanvasStatusMessage(text, tone)
}

/** The primary target's slice of [selection] - all the single-target tools ever need. */
/**
 * The id of the target the selection is kept under: from the document's puppet ([selectionTarget]), so reading
 * [vertices] (the status bar does) does not read a drag's preview; the preview only for what exists in it alone.
 */
internal fun CanvasEditor.selectionTargetId() : String? = (selectionTarget() ?: target())?.id

internal fun CanvasEditor.geometryEditStagesImpl() : List<String> = if (state.previewModel?.modifierEvaluation == null) listOf("final") else
    listOf("base") + state.previewModel!!.modifierEvaluation!!.entries
        .filter { it.status == io.github.psd2live.core.modifier.ModifierStatus.ACTIVE }
        .map { entry ->
            if (entry.instance.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) "modifier:${entry.instance.id}"
            else "after:${entry.instance.id}"
        } +
        listOf("final")

internal fun CanvasEditor.stageInstanceId(stage: String) : String? = when {
    stage.startsWith("modifier:") -> stage.removePrefix("modifier:")
    stage.startsWith("after:") -> stage.removePrefix("after:")
    else -> null
}

internal fun CanvasEditor.stageEntryInfo(stage: String) : Triple<String, Boolean, String>? {
    val id = stageInstanceId(stage) ?: return null
    val entry = state.previewModel?.modifierEvaluation?.entries?.firstOrNull { it.instance.id == id }
    val isAuthorEdits = entry?.instance?.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE
    val name = entry?.instance?.config?.get("name")?.jsonPrimitive?.contentOrNull
        ?: entry?.instance?.type?.let { if (it == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE) tr("modifier.authorEdits") else io.github.psd2live.ui.views.modifierName(it) }
        ?: stage
    return Triple(id, isAuthorEdits, name)
}

internal fun CanvasEditor.geometryEditStageLabelImpl(stage: String) : String {
    val (id, isAuthorEdits, name) = stageEntryInfo(stage) ?: return tr("editor.deformation.stage.$stage")
    return if (isAuthorEdits) name
    else tr("editor.deformation.stage.after", name, id)
}

internal fun CanvasEditor.geometryEditStageDescriptionImpl(stage: String) : String {
    val (id, _, name) = stageEntryInfo(stage) ?: return tr("editor.deformation.stage.$stage.desc")
    return tr("editor.deformation.stage.after.desc", name, id)
}

internal fun CanvasEditor.changeGeometryEditStageImpl(stage: String) {
    if (busy || dragging) return
    val normalized = if (stage == "auto") "final" else stage
    try {
        if (normalized != "final" || state.previewModel?.modifierEvaluation != null) {
            GeometryEditStages.resolve(requireNotNull(state.previewModel), normalized)
        }
        cancel(); geometryEditStage = normalized
        vertices = emptySet(); selectedEdges = emptySet(); selectedFaces = emptySet()
        error = null
    } catch (failure: IllegalArgumentException) { error = failure.message }
}

/** When editing at `after:<id>`, advance the stack cursor onto the newly created/updated manual stage right after `<id>`. */
internal fun CanvasEditor.advanceAfterStageCursor() {
    if (!geometryEditStage.startsWith("after:")) return
    val afterId = geometryEditStage.removePrefix("after:")
    val stack = state.previewModel?.modifierEvaluation?.stack ?: return
    val idx = stack.instances.indexOfFirst { it.id == afterId }
    val next = stack.instances.getOrNull(idx + 1) ?: return
    if (next.type == io.github.psd2live.core.modifier.ModifierAuthorEdits.TYPE && next.enabled) {
        geometryEditStage = "modifier:${next.id}"
    }
}

internal fun CanvasEditor.editStageCommand(command: JsonObject) : JsonObject {
    val op = command["op"]?.jsonPrimitive?.contentOrNull
    val stageForOp = when {
        hierarchyMode == EditHierarchyMode.DEFORM -> capturedEditStage ?: geometryEditStage
        hierarchyMode == EditHierarchyMode.SELECT &&
            op in setOf("canvas_geometry", "set", SceneBezierEdits.OP) ->
            capturedEditStage ?: geometryEditStage
        else -> "auto"
    }
    return GeometryEditStages.withStage(GeometryEditIntent.withMode(command, capturedCorrectionMode ?: geometryCorrectionMode), stageForOp)
}

internal fun CanvasEditor.snapEditToNearestKeys(kind: String, id: String, onReady: () -> Unit) : Boolean =
    snapEditTargetsToNearestKeys(listOf(kind to id), onReady)

internal fun CanvasEditor.snapEditTargetsToNearestKeys(targets: List<Pair<String, String>>, onReady: () -> Unit) : Boolean {
    val source = editSource ?: return true
    val targetAxes = targets.flatMap { (kind, id) -> source.keyformAxesFor(kind, id) }
    val parameterAxes = source.parameterKeyMarks().mapNotNull { (parameterId, marks) ->
        val keys = marks.allKeys
        if (keys.isEmpty()) null else KeyformAxis(parameterId, keys.toFloatArray())
    }
    return viewModel.snapAxesToNearestKeysOnModel(targetAxes + parameterAxes, source, onReady)
}

internal fun CanvasEditor.selectDeformationParametersImpl(ids: Collection<ParameterId>) {
    if (ids.size == 1) {
        val single = ids.first().raw
        if (deformationParameters.size == 1 && deformationParameters[0] == single) return
    }
    val next = ids.map { it.raw }.distinct()
    if (deformationParameters != next) deformationParameters = next
}

/** Whether the mode picks a mesh's points by vertex, edge or face ([elementMode]): Deform and Edit alike. */
internal fun CanvasEditor.pointElementModesImpl() : Boolean = hierarchyMode == EditHierarchyMode.EDIT || hierarchyMode == EditHierarchyMode.DEFORM

internal fun CanvasEditor.draftScope() = viewModel.uiState.value.let {
    CanvasDraftScope(it.projectId, it.projectOpenGeneration, it.activeWorkspace.id, canvasId)
}

internal fun <I, F> CanvasEditor.startInput(targetId: String, frame: F, inputs: List<I>) : CanvasInputBuffer<I, F>? {
    val expected = viewModel.currentWorkspaceState() ?: return null
    val source = state.previewModel ?: return null
    return CanvasInputBuffer(expected, draftScope(), source, state.parameterValues.toMap(), targetId, frame, inputs)
}

internal fun CanvasEditor.clearMeshElementSelection() {
    selection = emptyMap()
    selectedEdges = emptySet()
    selectedFaces = emptySet()
}

/**
 * Drops index selections the document no longer has. A commit from another canvas, an undo or a
 * panel can change the mesh this canvas was editing.
 */
internal fun CanvasEditor.reconcileWithDocumentImpl() {
    if (busy || dragging) return
    val validStage = geometryEditStage in geometryEditStages() ||
        (geometryEditStage.startsWith("modifier:") && "after:${geometryEditStage.removePrefix("modifier:")}" in geometryEditStages()) ||
        (geometryEditStage.startsWith("after:") && "modifier:${geometryEditStage.removePrefix("after:")}" in geometryEditStages())
    if (!validStage) {
        geometryEditStage = "final"; error = tr("editor.deformation.stage.unavailable")
    }
    val layerIds = state.previewModel?.analysis?.layers?.mapTo(HashSet()) { it.source.id.raw }
    if (layerIds != null) {
        val nextObjects = objects.filterTo(LinkedHashSet()) { it in layerIds }
        if (nextObjects.size != objects.size) objects = nextObjects
    }
    val paths = editSource?.deformPaths?.mapTo(HashSet()) { it.id }
    if (paths != null && activePath != null && activePath !in paths) {
        activePath = null
        pathPoint = -1
    }
    val t = target()
    val counts = (preview ?: editSource)?.drawables.orEmpty()
        .associate { it.id.raw to (it.mesh?.vertexCount ?: 0) }
    val nextSelection = selection.mapValues { (id, set) ->
        val count = if (id == t?.id) t.count else counts[id] ?: 0
        set.filterTo(LinkedHashSet()) { it in 0 until count }
    }.filterValues { it.isNotEmpty() }
    if (nextSelection != selection) selection = nextSelection
    val faces = (t?.indices?.size ?: 0) / 3
    val nextFaces = selectedFaces.filterTo(LinkedHashSet()) { it in 0 until faces }
    if (nextFaces.size != selectedFaces.size) selectedFaces = nextFaces
    if (t == null || t.kind != "mesh") {
        if (selectedEdges.isNotEmpty()) selectedEdges = emptySet()
        ensureValidElementFocus()
        return
    }
    val live = MeshTopology.uniqueEdges(t.indices)
    val nextEdges = selectedEdges.filterTo(LinkedHashSet()) { it in live }
    if (nextEdges.size != selectedEdges.size) selectedEdges = nextEdges
    ensureValidElementFocus()
}

internal fun CanvasEditor.cancelImpl() {
    clearPendingDrag()
    dismissPickMenu()
    skeletonEntrySerial++
    if (busy) return
    val restoredCageAngle = if (cageDragging || cageAnchorDragging) cageAtPress?.frameAngleDeg else null
    if (cageDragging) {
        transformCage = cageAtPress
        clearCageDragState()
    } else if (cageAnchorDragging) {
        transformCage = cageAtPress
        cageAnchorDragging = false
        activeCageHandle = CageHandle.None
        cageAtPress = null
    }
    autoFittedCage = null
    if (poseDrag != null) {
        poseDrag = null; draggingIkTargetId = null; ikTargetDragOrigin = null; ikTargetDragValues = null; ikTargetPoseDraft = null
        viewModel.cancelParameterScrub()
    }
    cancelPaintTransform()
    // Every tip edits pixels as it goes, so an abandoned gesture has to give them back.
    val session = paintSession
    if (isPainting && session != null && tool != CanvasTool.PAINT_TRANSFORM) {
        session.abandonStroke()
        session.refreshPreview()
    }
    endBrushAdjust(cancel = true)
    clearInflatePinState()
    preview = null; pending = null; dragging = false; targetAtPress = null; original = null; topologyFills = null
    swingHandle = null
    interiorTool.cancel()
    featureTool.cancel()
    simObstacleTool.cancel()
    simCollisionPaintTool.cancel()
    simTextureDirectionTool.cancel()
    knifeDraft = emptyList(); knifeDrawableId = null; subdividing = false; subdivideEdges = emptySet()
    knifeHover = null; knifeSnapKind = null
    meshAddChainVertex = null; meshAddChainDrawableId = null; meshAddDragStartVertex = null; meshAddDragCurrent = null
    meshAddPreviewBlocked = false; meshAddHoveredEdge = null; meshAddDragMoved = false
    meshErasing = false; meshDeleteClickPending = false
    meshDeletePressVertex = null; meshDeletePressEdge = null
    meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
    meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
    splitDragState = null
    splitSession?.finishCurrentCurve()
    placementInput = null; knifeInput = null; pathInput = null
    placement = null; placementHandle = PlacementHandle.NONE; placementDragStart = null; placementDragSnapshot = null
    glueStroking = false
    weightStroking = false
    weightStroke = emptyMap()
    weightGradient = null
    weightStrokePose = null
    weightStrokePoints.clear()
    glueStrokeA = emptySet()
    glueStrokeB = emptySet()
    poseDrag = null
    activeBezierAnchor = null; activeBezierHandle = null; activeBezierHandleStart = null
    selectedBezierAnchor = null; stickyBezierHoverAnchor = null
    activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
    marquee = emptyList(); pendingEditObjectPick = null; pendingBrushObjectPick = null; pendingBrushUsesEditMeshes = false; draft = emptyList(); draftPathId = null; drawingPath = false
    pathDragging = false
    axis = null; gestureState = null; objectTargets = emptyList(); pendingObjects = emptyList()
    activeHandle = BoundingHandle.NONE
    initialBounds = null
    boxDrag = false; dragIndices = emptyList(); softWeightsAtPress = emptyList()
    endTransformBox()
    anchorDragging = false
    isPainting = false; isSampling = false; paintStrokeStart = null; paintStrokeCurrent = null
    paintSelectDraft = emptyList(); paintQuickStroke = mutableListOf(); paintStabilizerInHand = null
    // The frame belongs to the tool session, so cancelling is the only thing that drops it, anchor and all.
    frameAngle = restoredCageAngle ?: 0f
    transformAnchor = null
    initialScreenPoints = emptyList()
}

internal fun CanvasEditor.resetSelectionImpl() {
    if (!busy) cancel()
    selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
    activePath = null; pathPoint = -1; pathDragging = false
}

/**
 * Arms [next]. Creation tools ride the create strip and do not switch [hierarchyMode] (except
 * leaving paint). Other tools whose mode palette does not offer them still enter their mode first.
 */
internal fun CanvasEditor.activateToolImpl(next: CanvasTool) {
    if (busy) return
    val resolved = if (next == CanvasTool.TRANSFORM) {
        if (hierarchyMode == EditHierarchyMode.PAINT) CanvasTool.PAINT_TRANSFORM else CanvasTool.SELECT
    } else next
    skeletonEntrySerial++
    endTemporarySelection()
    if (resolved in CREATION_TOOLS) {
        activateCreationTool(resolved)
        return
    }
    createSessionReturnMode = null
    if (resolved in SKELETON_TOOLS) {
        // The skeleton tools are how the skeleton is reached, so arming one enters Skeleton mode on it.
        if (resolved == CanvasTool.SKELETON_EDIT) beginSkeletonEdit() else beginSkeletonPose()
        return
    }
    if (resolved !in palette()) {
        val mode = modeForTool(resolved)
        if (skeletonSelected) deselectSkeleton()
        if (!hasPartFor(mode)) { deferMode(mode, resolved); return }
        enterMode(mode)
    }
    // Another tool puts a free transform in hand down where it is, as Photoshop's Apply does.
    if (resolved != CanvasTool.PAINT_TRANSFORM) applyPaintTransform()
    cancel()
    switchBrushPresetDomain(resolved)
    tool = resolved
    if (resolved == CanvasTool.MESH_POINT) meshPointMode = MeshPointMode.POINT
    else if (resolved == CanvasTool.MESH_KNIFE) meshPointMode = MeshPointMode.LINE
    error = null
    // Warp Level 2 + Level 1 coexistence: activating a deform brush or vertex marquee on a Level-2-only Warp
    // automatically enables Level 1 so the user can sculpt/select lattice vertices immediately.
    if (isRigMode && target()?.kind == "warp" && 1 !in editLevels &&
        (resolved in DEFORM_BRUSH_TOOLS || resolved == CanvasTool.LASSO_SELECT || resolved == CanvasTool.BRUSH_SELECT)
    ) {
        switchEditLevels(editLevels + 1)
    }
    if (resolved == CanvasTool.PAINT_TRANSFORM && hierarchyMode == EditHierarchyMode.PAINT) beginPaintTransform()
    if (resolved == CanvasTool.LASSO_SELECT) selectionStyle = SelectionStyle.LASSO
    else if (resolved == CanvasTool.SELECT) selectionStyle = SelectionStyle.BOX
    clearHover()
}

/**
 * A mode nothing is selected for is asked for, not entered: the request is remembered and the canvas
 * stays in Rig mode, which is the mode that can answer the prompt it raises.
 */
internal fun CanvasEditor.setHierarchyModeImpl(next: EditHierarchyMode) {
    if (busy) return
    val normalized = if (next == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else next
    if (normalized != EditHierarchyMode.DEFORM) {
        exitElementFocus()
        lastWorkMode = normalized
        endTemporaryWarp()
    }
    if (normalized != EditHierarchyMode.SKELETON) skeletonEntrySerial++
    endTemporarySelection()
    if (normalized == EditHierarchyMode.SKELETON) {
        if (hierarchyMode == EditHierarchyMode.SKELETON) return
        if (placement != null) cancelPlacement()
        // Without an armature the mode waits on the canvas's create button rather than proposing one.
        enterSkeletonMode(if (committedSkeleton?.enabled == true) CanvasTool.SKELETON_POSE else CanvasTool.SKELETON_EDIT)
        return
    }
    if (!hasPartFor(normalized)) { deferMode(normalized, null); return }
    enterMode(normalized)
}

internal data class TemporarySelection(
    val mode: EditHierarchyMode,
    val tool: CanvasTool,
    val selection: Map<String, Set<Int>>,
    val objects: Set<String>,
    val layerId: String?,
    val deformerId: String?,
    val skeleton: Boolean,
    val deferred: DeferredMode?,
)

/** Suspend the mode without ending paint or skeleton drafts. Key repeat must not overwrite it. */
internal fun CanvasEditor.beginTemporarySelectionImpl() : Boolean {
    if (temporarilySelecting) return true
    if (busy || inGesture || adjustingBrush || drawingPath || placement != null || state.previewModel == null) return false
    temporarySelection = TemporarySelection(hierarchyMode, tool, selection, objects,
        state.selectedLayerId, state.selectedDeformerId, skeletonSelected, deferredMode)
    deferredMode = null
    hierarchyMode = EditHierarchyMode.DEFORM
    tool = CanvasTool.SELECT
    selection = emptyMap()
    clearHover()
    return true
}

/** Keep the new object pick, restoring the old mode and tool whenever the new target supports them. */
internal fun CanvasEditor.endTemporarySelectionImpl() {
    val previous = temporarySelection ?: return
    temporarySelection = null
    if (inGesture) cancel()
    val sameTarget = objects == previous.objects && state.selectedLayerId == previous.layerId &&
        state.selectedDeformerId == previous.deformerId && skeletonSelected == previous.skeleton
    hierarchyMode = previous.mode
    tool = previous.tool
    selection = if (sameTarget) previous.selection else emptyMap()
    deferredMode = previous.deferred
    if (previous.mode == EditHierarchyMode.SKELETON && !skeletonSelected) {
        if (takeSkeleton(allowEmpty = true)) switchSkeletonTool(previous.tool)
        else hierarchyMode = EditHierarchyMode.DEFORM
    }
    if (previous.deferred != null) {
        resolveDeferredMode()
    } else if (!hasPartFor(previous.mode)) {
        deferMode(previous.mode, previous.tool)
    } else if (previous.mode == EditHierarchyMode.PAINT) {
        startPaintSession(forceReload = false)
    }
    clearHover()
}

internal fun CanvasEditor.toggleQuickPreviewImpl() {
    if (busy || inGesture || adjustingBrush || drawingPath || placement != null) return
    endTemporarySelection()
    val current = viewModel.uiState.value.activeWorkspace.canvases.firstOrNull { it.id == canvasId } ?: return
    showCanvasMode(if (current.mode == CanvasMode.PREVIEW) CanvasMode.EDIT else CanvasMode.PREVIEW)
    viewModel.requestCanvasFocus(canvasId)
}

/** Switches this canvas between editing and preview, as the canvas mode menu's Preview row does. */
internal fun CanvasEditor.showCanvasModeImpl(mode: CanvasMode) {
    if (busy) return
    viewModel.setCanvasMode(canvasId, mode)
}

/** The left toolbar's tools for the current mode. */
internal fun CanvasEditor.palette() : List<CanvasTool> = toolbarGroups(hierarchyMode).flatten()

/**
 * Re-fits the mode to a target that changed kind — the skeleton picked, or dropped for a layer. The
 * mode stays if it still has something to act on, and falls back to Object mode otherwise.
 */
internal fun CanvasEditor.settleModeOnTarget() {
    if (busy) return
    // Skeleton mode is the skeleton as the target; once something else is picked, it has nothing left to do.
    if (hierarchyMode == EditHierarchyMode.SKELETON && !skeletonSelected) { enterMode(EditHierarchyMode.DEFORM); return }
    if (!hasPartFor(hierarchyMode)) { enterMode(EditHierarchyMode.DEFORM); return }
    if (tool !in palette()) {
        cancel()
        tool = palette().first()
    }
}

/**
 * Whether [mode] has the part it works on.
 *
 * Unified Rig mode (DEFORM / legacy SELECT) works with or without a selection — it never bounces to a deferred
 * mode. Other specialized modes wait for a compatible part.
 */
internal fun CanvasEditor.hasPartFor(mode: EditHierarchyMode) : Boolean = when {
    mode == EditHierarchyMode.SELECT || mode == EditHierarchyMode.DEFORM -> true
    // Skeleton mode brings its own target, offering to create an armature when there is none.
    mode == EditHierarchyMode.SKELETON -> state.previewModel != null
    // With the skeleton picked there is no drawable for the other modes to work on.
    skeletonSelected -> false
    // No rig, no part: the canvas that would pick one is not there either, and there is no model for
    // [target] to read. The request waits, which is what it does anyway.
    state.previewModel == null -> false
    // Paint repaints one layer's pixels. A deformer is a target these modes can edit but not paint, and
    // entering paint mode on one would leave the session and the tools alike with nothing to draw on.
    mode == EditHierarchyMode.PAINT -> target(deformerId = null)?.kind == "mesh"
    // Vertex groups live on meshes; capsule obstacles can also be edited whenever a simulation exists.
    mode == EditHierarchyMode.SIMULATE -> target()?.kind == "mesh" || io.github.psd2live.core.sim.SimulationCatalog.entries(state.rigEdits).isNotEmpty()
    else -> target() != null
}

/**
 * The mode a tool belongs to when the current palette does not offer it.
 * Creation tools are handled separately and never force Edit.
 */
internal fun CanvasEditor.modeForTool(tool: CanvasTool) : EditHierarchyMode = when {
    tool == CanvasTool.TRANSFORM || tool == CanvasTool.INTERIOR || tool == CanvasTool.FEATURE -> EditHierarchyMode.DEFORM
    tool in SKELETON_TOOLS -> EditHierarchyMode.SKELETON
    tool in PAINT_TOOLS -> EditHierarchyMode.PAINT
    tool in WEIGHT_TOOLS || tool == CanvasTool.SIM_OBSTACLE || tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION -> EditHierarchyMode.SIMULATE
    tool == CanvasTool.SUBDIVIDE || tool == CanvasTool.MESH_POINT || tool == CanvasTool.MESH_DELETE || tool == CanvasTool.MESH_KNIFE || tool == CanvasTool.ARTMESH_SPLIT -> EditHierarchyMode.EDIT
    else -> EditHierarchyMode.DEFORM
}

/**
 * Remembers [next] for the first part the user selects, and puts Rig mode in force to make that
 * selection: Rig mode is the one that picks, so the request waits in the mode that answers it.
 */
internal fun CanvasEditor.deferMode(next: EditHierarchyMode, tool: CanvasTool?) {
    val request = DeferredMode(next, tool)
    enterMode(EditHierarchyMode.DEFORM)
    deferredMode = request
}

/**
 * Enters the mode a request was waiting for, now that its part is selected.
 */
internal fun CanvasEditor.resolveDeferredModeImpl() {
    val request = deferredMode ?: return
    if (busy) return
    if (request.tool in CREATION_TOOLS) {
        if (request.tool == CanvasTool.GLUE) {
            deferredMode = null
            activateCreationTool(request.tool)
            return
        }
        if (request.tool == CanvasTool.CREATE_WARP && warpAddTo == WarpAddTo.CHILD_OF_SELECTED_DEFORMER) {
            if (state.selectedDeformerId == null) return
            deferredMode = null
            activateCreationTool(request.tool)
            return
        }
        if (target()?.kind != "mesh") return
        deferredMode = null
        activateCreationTool(request.tool!!)
        return
    }
    if (!hasPartFor(request.mode)) return
    enterMode(request.mode)
    request.tool?.let { activateTool(it) }
}

/**
 * Puts [next] in force. Creation tools are disarmed when the mode changes — they belong to the
 * create session, not to a hierarchy mode.
 */
internal fun CanvasEditor.enterMode(next: EditHierarchyMode) {
    if (busy) return
    val normalized = if (next == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else next
    deferredMode = null
    createSessionReturnMode = null
    cancel()
    val prev = hierarchyMode
    // Leaving Skeleton mode keeps an open edit, and gives the skeleton up as the target unless the mode
    // gone to is Rig mode, which can hold it - when there is one. Entering it takes the skeleton.
    if (normalized != EditHierarchyMode.SKELETON) {
        commitSkeletonDraft()
        if (skeletonSelected && (normalized != EditHierarchyMode.DEFORM || committedSkeleton == null)) skeletonSelected = false
    } else if (!takeSkeleton(allowEmpty = true)) {
        return
    }
    hierarchyMode = normalized
    // Edit and Rig (DEFORM) modes both support multi-mesh selections; other modes keep the primary's slice alone.
    if (normalized != EditHierarchyMode.EDIT && normalized != EditHierarchyMode.DEFORM) {
        selection = target()?.id?.let { id -> selection.filterKeys { it == id } }.orEmpty()
    }
    if (prev == EditHierarchyMode.PAINT && normalized != EditHierarchyMode.PAINT) {
        finishPaintSession()
    }
    if (normalized == EditHierarchyMode.PAINT) {
        startPaintSession(forceReload = true)
    } else if (normalized == EditHierarchyMode.DEFORM) {
        if (2 in editLevels) ensureBezierState()
    }
    if (tool !in palette()) {
        tool = if (normalized == EditHierarchyMode.SKELETON && committedSkeleton?.enabled != true) CanvasTool.SKELETON_EDIT else palette().first()
    }
    if (normalized == EditHierarchyMode.SKELETON && tool == CanvasTool.SKELETON_EDIT && skeletonDraft == null) openSkeletonDraft()
    clearHover()
}

/** Esc with the simulation obstacle tool: cancels an in-progress drag without committing, or clears selection. */
internal fun CanvasEditor.cancelSimObstacle() : Boolean = simObstacleTool.cancel().also { if (it) dragging = false }

/** Esc with the collision paint brush: cancels an active stroke without committing. */
internal fun CanvasEditor.cancelSimCollisionPaint() : Boolean = simCollisionPaintTool.cancel().also { if (it) dragging = false }

/** Esc with the texture-direction brush: cancels an active stroke without committing. */
internal fun CanvasEditor.cancelSimTextureDirection() : Boolean = simTextureDirectionTool.cancel().also { if (it) dragging = false }

/** Esc with the feature tool: drops the handle held, leaving its move as it was. */
internal fun CanvasEditor.cancelFeature() : Boolean = featureTool.cancel().also { if (it) dragging = false }

/** A canvas-pixel point (Y down, as the deformer cascade outputs) on screen. */
internal fun CanvasEditor.swingScreenImpl(point: Pair<Float, Float>, viewport: CanvasViewport) =
    Offset(viewport.x(point.first).toFloat(), (viewport.offsetY + point.second * viewport.scale).toFloat())

/** The swing handles on screen, in hit priority: the tip, middle and corners sit above the pivots. */
internal fun CanvasEditor.swingHandlesImpl(viewport: CanvasViewport) : List<Pair<io.github.psd2live.core.SwingGizmo.Handle, Offset>> {
    val gizmo = viewModel.swingSession?.gizmo ?: return emptyList()
    return gizmo.handles().entries.sortedBy { if (it.key.name.startsWith("PIVOT")) 1 else 0 }
        .map { it.key to swingScreen(it.value, viewport) }
}

internal fun CanvasEditor.hitSwingHandle(pos: Offset, viewport: CanvasViewport) =
    swingHandles(viewport).firstOrNull { (it.second - pos).getDistance() <= 10f }?.first

internal fun CanvasEditor.dragSwing(handle: io.github.psd2live.core.SwingGizmo.Handle, pos: Offset, viewport: CanvasViewport) {
    val gizmo = viewModel.swingSession?.gizmo ?: return
    viewModel.updateSwingSettings(gizmo.drag(handle, viewport.canvasX(pos.x) to viewport.canvasY(pos.y)))
}

/** The selection as swing targets: its meshes and Warps. */
internal fun CanvasEditor.swingTargetsImpl() : List<String> {
    val t = target() ?: return emptyList()
    return objects.mapNotNull { target(model, it, null) }.ifEmpty { listOf(t) }
        .filter { it.kind == "mesh" || it.kind == "warp" }.map { it.id }.distinct()
}
