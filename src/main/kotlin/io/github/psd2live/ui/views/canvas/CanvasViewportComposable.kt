/**
 * Main interactive canvas viewport composable hosting Edit and Preview modes, camera controls,
 * pointer/keyboard input dispatch, onion skinning, guides, and GPU/software layer composition.
 */
package io.github.psd2live.ui.views

import io.github.psd2live.ui.SELECTION_TOOLS
import io.github.psd2live.ui.DirectSourceRenderBinding


import androidx.compose.ui.text.rememberTextMeasurer
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.ui.state.AppSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.PieMenuSlice
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.VERTEX_TOOLS
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isAltPressed
import io.github.psd2live.ui.state.isPrimaryPressed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.ui.parameterKeyMarks
import io.github.psd2live.ui.selectedParameterOwner
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.ui.CachedSkiaPicture
import io.github.psd2live.ui.SkiaRigPainter
import io.github.psd2live.ui.SourcePixelImages
import io.github.psd2live.ui.visibleCanvasGuideIds
import io.github.psd2live.ui.state.forCanvas
import io.github.psd2live.ui.state.SimulationView
import io.github.psd2live.ui.state.FramePacer
import io.github.psd2live.ui.state.previewPanelState
import io.github.psd2live.ui.state.previewValues
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import io.github.psd2live.ui.state.frameIntervalNanos
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PRIMARY_CANVAS_ID
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.state.MouseInput
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.state.CanvasFocusMode
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.LiveCanvasCamera
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import java.awt.Cursor
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun CanvasViewportComposable(
	mode: CanvasMode,
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
	canvasId: String = PRIMARY_CANVAS_ID,
	viewOptions: TabViewOptions = state.forCanvas(canvasId).activeTabView,
	cameraZoom: Float = state.forCanvas(canvasId).canvasZoom,
	cameraPanX: Float = state.forCanvas(canvasId).canvasPanX,
	cameraPanY: Float = state.forCanvas(canvasId).canvasPanY,
) {
    val editor = viewModel.canvasEditorFor(canvasId)
    val ownerState = state.forCanvas(canvasId)
    var temporarySelectKey by remember(canvasId, ownerState.activeWorkspace.id) { mutableStateOf<Key?>(null) }
    var springLoadedKey by remember(canvasId, ownerState.activeWorkspace.id) { mutableStateOf<Key?>(null) }
    var springLoadedAction by remember(canvasId, ownerState.activeWorkspace.id) { mutableStateOf<ShortcutAction?>(null) }
    val pieMenuController = remember(canvasId, ownerState.activeWorkspace.id) { PieMenuController() }
    var pieTriggerKey by remember(canvasId, ownerState.activeWorkspace.id) { mutableStateOf<Key?>(null) }
    // Not keyed on [mode]: a switch between editing and preview keeps this viewport, its measured size, camera,
    // painter and caches, and the state below follows the mode instead of being built again.
    key(ownerState.projectOpenGeneration, ownerState.activeWorkspace.id, canvasId) {
	// Hover belongs to the input session and is read directly during canvas draw,
	// so pointer hover never recomposes this viewport or any docked panel.
	val canvasState = ownerState
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val focusRequester = remember { FocusRequester() }
    val density = LocalDensity.current.density

	// Zero until the first layout: nothing is framed, hit-tested or rendered against a guessed size.
	var viewSize by remember { mutableStateOf(IntSize.Zero) }
	val sized = viewSize.width > 0 && viewSize.height > 0
	// Window position of this canvas. Dock toggles move the canvas without changing zoom or pan;
	// the mesh overlay has to redraw on that move or its picture stays at the old place.
	val canvasOriginState = remember { mutableStateOf(Offset.Zero) }
	var canvasOrigin by canvasOriginState
	val inEditMode = mode == CanvasMode.EDIT && (
		editor.hierarchyMode == EditHierarchyMode.EDIT ||
			editor.hierarchyMode == EditHierarchyMode.SIMULATE ||
			editor.inElementFocus
		)
	val showPreviewMesh = if (mode == CanvasMode.EDIT) viewOptions.showPreviewMesh else viewOptions.showMesh
	val showEditMesh = viewOptions.showEditMesh
	val showMesh = if (mode == CanvasMode.EDIT) {
		viewOptions.effectiveShowMesh(inEditMode)
	} else {
		viewOptions.showMesh
	}
	val showTexture = viewOptions.showTexture
	val showRotation = viewOptions.showRotation
	val showDeformPaths = viewOptions.showDeformPaths
	// Preview is view-only: selection, hover focus and selection-gated overlays stay on Edit.
	val allowSelectionChrome = mode == CanvasMode.EDIT
	val showSelectionBounds = allowSelectionChrome && viewOptions.showSelectionBounds &&
        !(editor.objectMode && editor.tool in SELECTION_TOOLS)
	val focusMode = if (allowSelectionChrome) viewOptions.effectiveFocusMode else CanvasFocusMode.NORMAL
	val dimUnselected = focusMode == CanvasFocusMode.DIM
	val filterSelectedOnly = focusMode == CanvasFocusMode.SOLO
	val dimUnselectedOpacity = viewOptions.dimUnselectedOpacity.coerceIn(
		TabViewOptions.MIN_DIM_UNSELECTED_OPACITY,
		TabViewOptions.MAX_DIM_UNSELECTED_OPACITY,
	)
	val camera = remember { LiveCanvasCamera(cameraZoom.toDouble(), cameraPanX.toDouble(), cameraPanY.toDouble()) }
	val lastPrimaryClickTimeMs = remember { LongArray(1) }
	val lastPrimaryClickPos = remember { arrayOf(Offset.Zero) }
	val hoverCursorState = remember { mutableStateOf(Cursor.getDefaultCursor()) }
	var showContextMenu by remember { mutableStateOf(false) }
	var contextMenuOffset by remember { mutableStateOf(Offset.Zero) }
	// The hit area the last preview click hit, highlighted until the next click; it fades in as other highlights do.
	var hitShown by remember { mutableStateOf<io.github.psd2live.document.RigHitArea?>(null) }
	val hitAlpha = remember { androidx.compose.animation.core.Animatable(0f) }
	LaunchedEffect(hitShown) {
		if (hitShown == null) hitAlpha.snapTo(0f)
		else { hitAlpha.snapTo(0f); hitAlpha.animateTo(1f, androidx.compose.animation.core.tween(io.github.psd2live.ui.theme.Motion.Fade,
			easing = androidx.compose.animation.core.LinearOutSlowInEasing)) }
	}
	val fpsCounter = remember { ActualFpsCounter() }
	// A paused preview still follows the pointer, so the frame pump must stay awake for a moment
	// after every pointer change instead of rendering the single frame a pause asks for. A plain
	// AtomicLong rather than snapshot state: only the pump coroutine reads it.
	val lastPointerActivityNanos = remember { AtomicLong(0L) }
	val lastTrackingPos = remember { arrayOf<Offset?>(null) }
	val pointerActivity = remember { Channel<Unit>(Channel.CONFLATED) }

    val renderKey = viewModel.canvasRenderKey(canvasId, mode)
    val frameFlow = remember(viewModel, renderKey) { viewModel.retainCanvasFrame(renderKey) }
    val awtWindow = LocalAwtWindow.current
    val softwareCanvas by AppSettings.softwareCanvasFlow.collectAsState()
    val gpuPrimary by SkiaGpu.primaryFlow.collectAsState()
    val gpuContextChanges by SkiaGpu.contextChanges.collectAsState()
    val previewGpu = remember(gpuPrimary, gpuContextChanges, awtWindow) { SkiaGpu.of(awtWindow) }
    val previewHole = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val previewHoleActive = remember { mutableStateOf(false) }
    fun setPreviewHoleActive(active: Boolean) {
        if (previewHole.getAndSet(active) != active) {
            javax.swing.SwingUtilities.invokeLater { previewHoleActive.value = previewHole.get() }
        }
    }
    fun clearLatchStates() {
        editor.endTemporarySelection()
        temporarySelectKey = null
        editor.clearSpringLatch()
        springLoadedKey = null
        springLoadedAction = null
        pieMenuController.dismiss()
        pieTriggerKey = null
    }

    DisposableEffect(viewModel, renderKey) {
        onDispose {
            viewModel.releaseRetainedCanvasFrame(renderKey)
            // Interaction state of the mode being left; the viewport itself stays.
            lastTrackingPos[0] = null
            showContextMenu = false
            camera.brushAdjustButton = null
            camera.temporarySelectButton = null
            camera.endDrag(previewGpu, mode == CanvasMode.PREVIEW && previewHole.get())
            if (mode == CanvasMode.EDIT) {
                clearLatchStates()
                editor.dismissPickMenu()
                editor.space = false
                editor.altHeld = false
                if (editor.inGesture) editor.cancel()
                if (editor.adjustingBrush) editor.endBrushAdjust(cancel = true)
                editor.clearHover()
            }
        }
    }

	// A capture in the settings panel swallows key events, including the Space release that
	// clears the pan latch, so drop it proactively — a stuck pan would look like a hung canvas.
	LaunchedEffect(mode, canvasState.keyCapture, canvasState.showExportDialog) {
		if (mode == CanvasMode.EDIT &&
			(canvasState.keyCapture != null || canvasState.showExportDialog)) editor.space = false
        if (canvasState.keyCapture != null || canvasState.showExportDialog) {
            clearLatchStates()
        }
	}

	// Rebinding happens in a modal that takes focus off the canvas. Pull it back on close so the
	// key the user just recorded works straight away instead of needing a click on the canvas.
	LaunchedEffect(canvasState.focusCanvasRequest) {
		if (canvasState.focusCanvasRequest > 0 && viewModel.state.value.activeCanvas.id == canvasId) focusRequester.requestFocus()
	}
    LaunchedEffect(mode, canvasState.selectedLayerId, canvasState.selectedLayerIds, canvasState.selectedDeformerId) {
        if (mode == CanvasMode.EDIT && !editor.inGesture && !editor.busy) {
            val selectedObjects = canvasState.selectedLayerIds.ifEmpty { setOfNotNull(canvasState.selectedLayerId) }
            // Edit and Rig (DEFORM) modes both support multi-mesh selections; picking a vertex on another mesh
            // of the set only moves the primary and must not drop the selection.
            val sameEditSet = (editor.hierarchyMode == EditHierarchyMode.EDIT || editor.isRigMode) &&
                canvasState.selectedDeformerId == null && editor.objects == selectedObjects
            if (!sameEditSet) editor.resetSelection()
            if (editor.objects != selectedObjects) editor.objects = selectedObjects
            // Vertex mode is only meaningful for the tools that edit points. Forcing it for the object
            // tools left `objects` populated while objectMode said otherwise, and the transform bounding
            // box — which is computed from objectMode — then framed a different set than the one a drag
            // actually moved.
            if(canvasState.selectedDeformerId!=null && editor.tool in VERTEX_TOOLS) { editor.objects=emptySet() }
            editor.ensureValidElementFocus()
        }
    }
    // A mode asked for without a selection waits for one, and this is where the wait ends: a selection
    // arriving from any view — the canvas pick, the hierarchy tree, the inspector — is what a deferred
    // request was for. Deliberately outside the guard above: an object pick happens on the press of a
    // gesture that is still live, and the request has to be answered whether or not that gesture is.
    LaunchedEffect(mode, canvasState.selectedLayerId, canvasState.selectedDeformerId) {
        if (mode != CanvasMode.EDIT) return@LaunchedEffect
        // A layer or deformer picked from any view replaces the skeleton as the target; its edit is kept.
        if (canvasState.selectedLayerId != null || canvasState.selectedDeformerId != null) editor.deselectSkeleton()
        editor.resolveDeferredMode()
    }
    LaunchedEffect(mode, canvasState.historySnapshot?.headNodeId, canvasState.parameterValues, canvasState.previewModel?.rig?.puppet) {
        if (mode == CanvasMode.EDIT) {
            // A pose drag is the one gesture whose whole output is parameter values, so its own writes
            // must not read as the document changing under it.
            // A swing handle drag patches the preview on every move for the same reason; an interior handle drag
            // edits a draft that its earlier release's commit, landing now, must not take back.
            if (!editor.busy && editor.inGesture && editor.poseDrag == null && !editor.swingDragging && !editor.interiorTool.dragging && !editor.simObstacleTool.dragging && !editor.simCollisionPaintTool.dragging && !editor.simTextureDirectionTool.dragging)
                editor.cancel()
            editor.reconcileWithDocument()
            if (!editor.busy && canvasState.previewModel != null) editor.target()?.let { t -> editor.vertices=editor.vertices.filter { it in 0 until t.count }.toSet() }
        }
    }
    val layoutAnimation = if (mode == CanvasMode.PREVIEW)
        viewModel.layoutAnimationPreview.collectAsState().value?.forState(canvasState) else null
    val sourcePreviewModel = layoutAnimation ?: canvasState.previewModel
    val timelineSkeleton = mode == CanvasMode.PREVIEW && layoutAnimation == null && viewModel.motionEditor.clipId != null &&
        !viewModel.motionEditor.playing && canvasState.showSkeleton && editor.bakedSkeleton != null
    DisposableEffect(editor, timelineSkeleton) {
        onDispose { if (timelineSkeleton && editor.poseDrag != null) editor.endPose() }
    }
    val layoutMotionPose = layoutAnimation != null && viewModel.motionEditor.clipId != null
    // Live drag puppets bypass composition and are resolved directly inside the composited art draw pass.
    val editPuppet = if (mode == CanvasMode.EDIT) editor.stagePuppet else null
    val referenceOpacityDraft by viewModel.referenceOpacityDraft.collectAsState()
    val previewModel = remember(sourcePreviewModel, editPuppet, referenceOpacityDraft) {
        sourcePreviewModel?.let { source ->
            val model = if (editPuppet != null) source.copy(rig = source.rig.copy(puppet = editPuppet)) else source
            referenceOpacityDraft?.preview(model) ?: model
        }
    }
	val paintSession = if (mode == CanvasMode.EDIT && editor.hierarchyMode == EditHierarchyMode.PAINT)
		editor.paintSession else null
	// Live pose is read directly inside CompositedCanvas draw passes (keyed by viewModel.livePoseVersion /
	// parameterScrubVersion) so motion playback and live pose updates never trigger Compose recomposition.
	val snapshotPreview = viewModel.parameterSnapshotPreviewFor(canvasId)
	val snapshotGeometry = remember(previewModel, snapshotPreview) {
		if (previewModel != null && snapshotPreview != null)
			RigCanvasSupport.evaluate(previewModel, snapshotPreview.previewValues(previewModel.rig.puppet.parameters))
		else null
	}
	// The onion skin: the shape a step away on either side, faded and tinted over the artwork. An open motion steps
	// through its frames around the playhead; otherwise the ghosts sit at the keys of the parameter being edited,
	// around its value. An editing aid only: neither the document nor an export sees it.
	val aids = viewOptions.aids
	// A playing motion shows its own frames; ghosts around a moving playhead would only flicker behind it.
	val onionPlaying = canvasState.animationEnabled || viewModel.motionEditor.playing
	val onionOn = mode == CanvasMode.EDIT && aids.onionSkin && previewModel != null && paintSession == null && snapshotPreview == null &&
		!onionPlaying
	val onionClip = if (onionOn) viewModel.editingMotionClip(canvasState) else null
	val onionParameter = if (onionOn && onionClip == null) editor.parameter?.let(::ParameterId)
		?.takeIf { id -> previewModel.rig.puppet.parameters.any { it.id == id } } else null
	val onionKeys = remember(previewModel?.rig?.puppet, onionParameter, canvasState.selectedLayerId, canvasState.selectedDeformerId) {
		val model = previewModel
		if (model == null || onionParameter == null) emptyList() else {
			val puppet = model.rig.puppet
			// The keys of the object being edited, or of the whole rig when it has none on this parameter.
			val owner = puppet.selectedParameterOwner(canvasState.selectedLayerId, canvasState.selectedDeformerId, model.rig.ownLayerIdByDrawableId)
			(owner?.let { puppet.parameterKeyMarks(it)[onionParameter]?.allKeys }?.takeIf { it.isNotEmpty() }
				?: puppet.parameterKeyMarks()[onionParameter]?.allKeys).orEmpty()
		}
	}
	val onionLivePose = if (onionOn) viewModel.livePoseShown.collectAsState().value else emptyMap()
	val onionBasePose = if (onionOn) viewModel.canvasPose(canvasState, onionLivePose) else emptyMap()
	val onionPoses: List<Pair<io.github.psd2live.ui.OnionGhost, Map<io.github.psd2live.rig.model.ParameterId, Float>>> = when {
		!onionOn -> emptyList()
		onionClip != null -> io.github.psd2live.ui.OnionSkin.frameGhosts(viewModel.motionEditor.playhead, onionClip.fps,
			aids.onionFrameStep, aids.onionBefore, aids.onionAfter, onionClip.duration, onionClip.loop).map { ghost ->
			val motion = io.github.psd2live.core.MotionClips.sampleAll(onionClip, ghost.value.toDouble(), loop = false)
				.filterKeys { it !in canvasState.lockedParameters }
			ghost to io.github.psd2live.core.boundedPreviewPose(onionBasePose + motion, previewModel.rig.puppet.parameters)
		}
		onionParameter != null -> {
			val current = onionBasePose[onionParameter]
				?: previewModel.rig.puppet.parameters.first { it.id == onionParameter }.default
			io.github.psd2live.ui.OnionSkin.keyGhosts(onionKeys, current, aids.onionBefore, aids.onionAfter)
				.map { ghost -> ghost to onionBasePose + (onionParameter to ghost.value) }
		}
		else -> emptyList()
	}
	// The ghosts are evaluated off the UI thread from the committed rig, the last ones staying up until the next are
	// ready. A drag or a slider scrub freezes them where they were, so a gesture never evaluates a ghost per frame.
	val onionFrozen = editor.inGesture || viewModel.parameterScrubActive
	val onionHeld = remember { arrayOfNulls<Pair<RigPreviewModel, List<Pair<io.github.psd2live.ui.OnionGhost,
		Map<io.github.psd2live.rig.model.ParameterId, Float>>>>>(1) }
	val requested = sourcePreviewModel?.takeIf { onionOn && onionPoses.isNotEmpty() }?.let { it to onionPoses }
	val onionRequest = if (onionFrozen && requested != null) onionHeld[0] ?: requested else requested
	androidx.compose.runtime.SideEffect { onionHeld[0] = onionRequest }
	val onionFrame by androidx.compose.runtime.produceState<OnionFrame?>(null, onionRequest) {
		val (model, poses) = onionRequest ?: run { value = null; return@produceState }
		value = OnionFrame(model, withContext(Dispatchers.Default) {
			// A newer request cancels this one between ghosts rather than after all of them.
			poses.map { (ghost, pose) -> ensureActive(); ghost to RigCanvasSupport.evaluate(model, pose) }
		})
	}
	val onionGeometry = onionFrame?.ghosts.orEmpty()
	val guideDrag = remember { CanvasGuideDrag() }
	val guideState = if (allowSelectionChrome) canvasState else canvasState.copy(
		selectedLayerId = null,
		selectedLayerIds = emptySet(),
		selectedDeformerId = null,
		hoveredLayerId = null,
		hoveredDeformerId = null,
	)
	val previewWarpIds = if (previewModel == null || mode != CanvasMode.PREVIEW) emptySet()
		else visibleCanvasGuideIds(previewModel, guideState, warp = true)
	val previewRotationIds = if (previewModel == null || mode != CanvasMode.PREVIEW) emptySet()
		else visibleCanvasGuideIds(previewModel, guideState, warp = false)
	val latestPreviewModel by rememberUpdatedState(previewModel)
	val viewportFor: (IntSize) -> CanvasViewport = remember(camera) {
		{ drawSize: IntSize ->
			val model = latestPreviewModel
			if (model == null) CanvasViewport(1.0, 0.0, 0.0, 1f, 1f)
			else camera.viewport(model, drawSize)
		}
	}
	val currentViewportFor by rememberUpdatedState(viewportFor)
	// A material dropped from the materials panel, or an image from the system, lands where the pointer is on this canvas.
	DisposableEffect(canvasId, mode) {
		fun canvasAt(root: Offset): Offset? {
			val local = root - canvasOrigin
			if (local.x < 0f || local.y < 0f || local.x > viewSize.width || local.y > viewSize.height) return null
			val viewport = currentViewportFor(viewSize)
			return Offset(viewport.canvasX(local.x), viewport.canvasY(local.y))
		}
		if (mode == CanvasMode.EDIT) {
			viewModel.materialDropTargets[canvasId] = ::canvasAt
			viewModel.fileDrops.register("canvas:$canvasId") zone@{ carried, x, y ->
				if (!carried.placeable) return@zone null
				val at = canvasAt(Offset(x, y)) ?: return@zone null
				io.github.psd2live.ui.state.FileDropIntent.PlaceOnCanvas(at.x to at.y, tr("drop.intent.place"))
			}
		}
		onDispose {
			viewModel.materialDropTargets.remove(canvasId)
			viewModel.fileDrops.unregister("canvas:$canvasId")
		}
	}
	val editingPainter = remember(previewModel?.atlas) { previewModel?.atlas?.let(::SkiaRigPainter) }
	DisposableEffect(editingPainter) { onDispose { editingPainter?.close() } }
	// Source pixels: samples each layer's authoritative ImageAsset raster directly instead of its packed atlas tile.
	// Runs natively on GPU (D3D12/Metal/OpenGL) via DirectSourceRenderBinding, with Skia SourcePixelImages as software fallback.
	val sourcePixels = mode == CanvasMode.EDIT && viewOptions.sourcePixels
	val gpuAvailable = previewGpu != null
	val gpuReady = !softwareCanvas && gpuAvailable && !CanvasGpu.failed
	val sourceImages = remember(previewModel, sourcePixels, gpuReady) {
		if (sourcePixels && !gpuReady) previewModel?.let(::SourcePixelImages) else null
	}
	DisposableEffect(sourceImages) { onDispose { sourceImages?.close() } }
	val artworkCache = remember { CachedSkiaPicture() }
	DisposableEffect(artworkCache) { onDispose { artworkCache.close() } }
	val snapshotArtworkCache = remember { CachedSkiaPicture() }
	DisposableEffect(snapshotArtworkCache) { onDispose { snapshotArtworkCache.close() } }
	val guideCache = remember { CanvasGuideImageCache() }
	// The GPU edit canvas and its overlay are composited together: the overlay paints over the artwork's hole.
	// Must require `previewGpu.composited.value` so when `windowCache=OFF`, Compose subscribes to `observeLiveFallback()`.
	val editComposited = mode == CanvasMode.EDIT && gpuReady && previewModel != null && previewGpu.composited.value
	SideEffect {
		editor.canvasComposited = editComposited
		editor.hasFallbackFrameDriver = mode == CanvasMode.EDIT && !editComposited
	}
	DisposableEffect(editor) {
		onDispose { editor.hasFallbackFrameDriver = false }
	}
	fun isCameraComposited(): Boolean = if (mode == CanvasMode.EDIT) editComposited else previewHole.get()
	val cameraLiveVersion: () -> Long = remember(camera) { { camera.version } }
	val artLiveVersion: () -> Long = remember(viewModel, camera, editor, mode) {
		{
			if (mode == CanvasMode.EDIT) editor.onFrameBegin()
			combineLiveVersions(
				camera.version,
				viewModel.parameterScrubVersion,
				viewModel.livePoseVersion,
				viewModel.liveHoverVersion(),
				if (mode == CanvasMode.EDIT) editor.artDrawVersion else 0L,
			)
		}
	}
	val overlayLiveVersion: () -> Long = remember(viewModel, camera, editor, mode) {
		{
			if (mode == CanvasMode.EDIT) editor.onFrameBegin()
			combineLiveVersions(
				camera.version,
				viewModel.parameterScrubVersion,
				viewModel.livePoseVersion,
				if (mode == CanvasMode.EDIT) {
					combineLiveVersions(
						editor.overlayDrawVersion,
						editor.simObstacleTool.liveVersion,
						editor.simCollisionPaintTool.liveVersion,
						editor.simTextureDirectionTool.liveVersion,
					)
				} else 0L,
			)
		}
	}
	val observeLiveFallback: () -> Unit = remember(camera, editor, mode) {
		{
			if (mode == CanvasMode.EDIT) editor.onFrameBegin()
			camera.observeFallback()
			if (mode == CanvasMode.EDIT) editor.observeLiveDrawFallback()
		}
	}
	LaunchedEffect(cameraZoom, cameraPanX, cameraPanY) {
		// A camera update can arrive after a newer pointer move. The local camera owns
		// the position during a drag; applying that older state makes the canvas jump back.
		camera.syncFromDocument(cameraZoom, cameraPanX, cameraPanY, previewGpu, isCameraComposited())
	}
	// One GPU view per canvas whatever its mode: a switch keeps its meshes and page textures on the GPU.
	val gpuKey = viewModel.canvasRenderKey(canvasId, CanvasMode.EDIT)
	val ghostKey = "$gpuKey#snapshot"
	val simulationKey = "$gpuKey#simulation"
	val onionKey = "$gpuKey#onion"
	val simulationGhost = remember { SimulationGhostMemo() }
	// The paint session this view's GPU texture holds in full; another session, or a new view, uploads all of it.
	val paintUploaded = remember(gpuKey) { arrayOfNulls<Any>(1) }
	DisposableEffect(gpuKey) { onDispose { CanvasGpu.release(gpuKey); CanvasGpu.release(ghostKey); CanvasGpu.release(simulationKey) } }
	// Ghost views no longer drawn give their textures back, as do all of them with the canvas.
	val onionViews = onionGeometry.size
	DisposableEffect(gpuKey, onionViews) {
		for (i in onionViews until 2 * io.github.psd2live.ui.CanvasAidOptions.MAX_ONION_GHOSTS) CanvasGpu.release("$onionKey$i")
		onDispose {}
	}
	DisposableEffect(gpuKey) {
		onDispose { for (i in 0 until 2 * io.github.psd2live.ui.CanvasAidOptions.MAX_ONION_GHOSTS) CanvasGpu.release("$onionKey$i") }
	}
	val drawnGeometry = remember { DrawnGeometryMemo() }
	// A session shown by the GPU hands it changed areas instead of painting preview tiles.
	LaunchedEffect(paintSession, gpuReady) { paintSession?.gpuPreview = gpuReady }
	// Brushes start at a size that suits the open document, and keep their share of it across documents.
	val documentLongSide = editor.documentLongSide
	LaunchedEffect(editor, documentLongSide) { editor.fitBrushesToDocument() }
	val guideLabelMeasurer = rememberTextMeasurer(cacheSize = 128)
	val guideLabels = remember { GuideLabelMemo() }
	val simulatedFrame = if (mode == CanvasMode.PREVIEW && canvasState.simulationPreviewId != null) {
		viewModel.simulationFrames.collectAsState().value
	} else null
	// The Layout reference images and their pixel handles, laid over or under Edit canvases; keeps encoded PNGs
	// undecoded across unrelated state emissions and compares by stable AssetPixelData instead of LayerRaster.
	val layoutReferences by remember(viewModel) {
		viewModel.state.map { s -> s.scene.references.mapNotNull { r -> s.assets.asset(r.assetId)?.pixels?.let { r to it } } }
			.distinctUntilChanged()
	}.collectAsState(emptyList())
	// Each material's pixels converted once while its pixel handle stays resident.
	val referenceImages = remember { java.util.WeakHashMap<io.github.psd2live.document.asset.AssetPixelData, androidx.compose.ui.graphics.ImageBitmap>() }
	fun referenceImage(pixels: io.github.psd2live.document.asset.AssetPixelData) = referenceImages.getOrPut(pixels) {
		val raster = pixels.decodeRaster()
		io.github.psd2live.ui.utils.rgbaImageBitmap(raster.width, raster.height, raster.rgba)
	}
	val selectedReferenceId = canvasState.selectedReferenceId
	val referenceInteraction = remember { ReferenceCanvasInteraction() }
	val referenceHandles = io.github.psd2live.ui.TransformHandles(unit = density)
	// Reference images pinned to another keyform than the edit pose, as reference layers pinned away.
	val pinnedAwayImages = canvasState.pinnedAwayReferenceImageIds
	// A reference being moved, scaled or turned on this canvas, shown as it goes until the edit lands. Only the draw
	// reads it, so a drag redraws the canvas without composing it again.
	LaunchedEffect(layoutReferences) {
		val activeId = referenceInteraction.referenceId ?: selectedReferenceId
		if (layoutReferences.firstOrNull { it.first.id == activeId }?.first?.locked == true) referenceInteraction.cancel()
		else referenceInteraction.settle()
	}
	LaunchedEffect(selectedReferenceId, mode) {
		if (mode != CanvasMode.EDIT || referenceInteraction.referenceId != selectedReferenceId) referenceInteraction.cancel()
	}
	val referencesShown = viewOptions.showReference && mode == CanvasMode.EDIT && layoutReferences.isNotEmpty()
	fun shownReferences() = if (!referencesShown) emptyList() else layoutReferences
		.map { (r, raster) -> (referenceInteraction.draft?.takeIf { it.id == r.id } ?: r) to raster }
		.map { (r, raster) -> (referenceOpacityDraft?.takeIf { it.target == io.github.psd2live.ui.state.ReferenceTarget.Image(r.id) }?.let { r.copy(opacity = it.opacity) } ?: r) to raster }
		.filter { (r, _) -> r.visible && r.id !in pinnedAwayImages }
	val layerDensity = remember(previewModel) {
		previewModel?.analysis?.layers?.associate { it.source.id.raw to io.github.psd2live.application.WorkspaceViewRenderer.texelsPerUnit(it.source) }.orEmpty()
	}
	val runningSimulation = simulatedFrame?.takeIf { mode == CanvasMode.PREVIEW && it.simulationId == canvasState.simulationPreviewId }
	// The live simulation replaces its meshes' vertices, which only the software painter can draw; or, laid over the
	// export, is drawn faded on top of it; or this canvas shows the export alone, beside one showing the reference.
	val simulated = runningSimulation?.takeIf { viewOptions.simulationView == SimulationView.REFERENCE }
	val simulationOverlay = runningSimulation?.takeIf { viewOptions.simulationView == SimulationView.OVERLAY }
	val previewBackend by viewModel.previewBackend.collectAsState()
	val previewAdvanced by AppSettings.previewAdvancedFlow.collectAsState()
	val previewFrameRate by AppSettings.previewFrameRateFlow.collectAsState()
	val background = canvasState.canvasBackground
	val checkerLight = background.checkerLight?.let(::opaqueColor) ?: colors.checkerLight
	val checkerDark = background.checkerDark?.let(::opaqueColor) ?: colors.checkerDark
	val checkerboardBrush = remember(checkerLight, checkerDark, background.checkerSize) {
		createCheckerboardBrush(checkerLight, checkerDark, background.checkerSize)
	}
	val solidBackground = background.solidColor?.let(::opaqueColor) ?: colors.checkerDark
	// One pose for the whole tab: artwork, diagnostic geometry and hit-testing. A paused preview
	// is still live here, because the follow keeps moving the pose after the motion stops.
	val informationLive = canvasState.animationEnabled || layoutMotionPose ||
		(mode == CanvasMode.PREVIEW && canvasState.mouseTrackingEnabled)
	fun informationPose(frame: io.github.psd2live.core.PreviewFrame?) =
		informationPreviewPose(
			viewModel.parameterScrubPose(canvasState, canvasState.parameterValues),
			canvasState.previewParameterValues,
			frame,
			informationLive,
		)

	val latestPreviewGpu by rememberUpdatedState(previewGpu)
	LaunchedEffect(frameFlow) {
		// Collect on Main.immediate instead of Compose's FlushCoroutineDispatcher: frameFlow emits on every
		// preview frame, and resuming on FlushCoroutineDispatcher would mark BaseComposeScene.hasInvalidations()
		// true every frame and force WindowCompositor to record + RTree-index the entire UI window on every tick.
		withContext(Dispatchers.Main.immediate) {
			frameFlow.collect { frame ->
				if (frame == null) {
					fpsCounter.reset()
					camera.setFps(0f, latestPreviewGpu, previewHole.get())
				} else {
					val measured = fpsCounter.record(System.nanoTime())
					if (measured != null) camera.setFps(measured, latestPreviewGpu, previewHole.get())
				}
			}
		}
	}

	fun editorGuard(block: () -> Unit) {
		try {
			block()
		} catch (failure: kotlinx.coroutines.CancellationException) {
			throw failure
		} catch (failure: Exception) {
			editor.error = failure.message?.takeIf { it.isNotBlank() } ?: "Failed requirement."
		}
	}
	fun notePointerActivity() {
		lastPointerActivityNanos.set(System.nanoTime())
		pointerActivity.trySend(Unit)
	}

	fun syncEditorViewport() {
		if (mode == CanvasMode.EDIT && sized) {
			latestPreviewModel?.let { editor.viewport = camera.viewport(it, viewSize) }
		}
	}

	fun notePendingCamera() {
		viewModel.notePendingCanvasCamera(
			canvasState.projectOpenGeneration,
			canvasState.activeWorkspace.id,
			canvasId,
			camera.tabCamera(),
		)
	}

	fun persistCamera() {
		if (!camera.cameraDirty) return
		camera.markClean()
		viewModel.setCanvasView(camera.zoom.toFloat(), camera.panX.toFloat(), camera.panY.toFloat(), canvasId, mode)
	}

	// The document learns the camera once the wheel settles; a pan still hands it over on release.
	// Until then the view model knows the camera too, so a mode or workspace switch carries it.
	LaunchedEffect(camera) {
		camera.persistSignal.receiveAsFlow().collectLatest {
			delay(CAMERA_PERSIST_DELAY_MILLIS)
			if (camera.cameraDirty && !camera.isDragging) persistCamera()
		}
	}

	// A workspace switch can remove this viewport before it receives Release.
	DisposableEffect(viewModel, canvasId, canvasState.projectOpenGeneration, canvasState.activeWorkspace.id) {
		val projectGeneration = canvasState.projectOpenGeneration
		val workspaceId = canvasState.activeWorkspace.id
		onDispose {
			val current = viewModel.state.value
			if (camera.cameraDirty && current.projectOpenGeneration == projectGeneration && current.activeWorkspace.id == workspaceId) {
				persistCamera()
			}
		}
	}

	fun resetCamera() {
		camera.setCamera(1.0, 0.0, 0.0, dirty = false, gpu = previewGpu, compositedActive = isCameraComposited())
		syncEditorViewport()
		viewModel.setCanvasView(1f, 0f, 0f, canvasId, mode)
	}

	fun frameSelection() {
		val model = previewModel ?: return
		val viewport = camera.viewport(model, viewSize)
		val targets = if (editor.objectMode) editor.objects.mapNotNull { editor.target(editor.model, it, null) } else listOfNotNull(editor.target())
		val points = targets.flatMap { t -> editor.screen(t.geometry.points, t, viewport).filterIndexed { i, _ -> editor.objectMode || editor.vertices.isEmpty() || i in editor.vertices } }
		if (points.isEmpty()) { resetCamera(); return }
		val minX = points.minOf { it.x }; val maxX = points.maxOf { it.x }; val minY = points.minOf { it.y }; val maxY = points.maxOf { it.y }
		val factor = minOf((viewSize.width - 120 * density).coerceAtLeast(50f) / (maxX - minX).coerceAtLeast(30f), (viewSize.height - 140 * density).coerceAtLeast(50f) / (maxY - minY).coerceAtLeast(30f))
		val next = (camera.zoom * factor).coerceIn(0.05, 64.0)
		val actual = next / camera.zoom
		val nextPanX = -((minX + maxX) / 2.0 - viewSize.width / 2.0 - camera.panX) * actual
		val nextPanY = -((minY + maxY) / 2.0 - viewSize.height / 2.0 - camera.panY) * actual
		camera.setCamera(next, nextPanX, nextPanY, dirty = false, gpu = previewGpu, compositedActive = isCameraComposited())
		syncEditorViewport()
		viewModel.setCanvasView(next.toFloat(), nextPanX.toFloat(), nextPanY.toFloat(), canvasId, mode)
	}
	LaunchedEffect(viewModel.interior.frameRequest) {
		if (viewModel.interior.frameRequest > 0 && canvasId == viewModel.state.value.activeCanvas.id) {
			val previous = editor.objects
			try { editor.objects = setOfNotNull(viewModel.state.value.selectedLayerId); frameSelection() } finally { editor.objects = previous }
			viewModel.interior.frameRequest = 0
		}
	}

	fun computeViewport(model: RigPreviewModel, width: Int, height: Int, margin: Int = 34): CanvasViewport =
		camera.viewport(model, IntSize(width, height), margin)

	fun zoomAt(mouseX: Float, mouseY: Float, wheelDelta: Float) {
		val model = previewModel ?: return
		val oldViewport = computeViewport(model, viewSize.width, viewSize.height)
		val canvasX = (mouseX - oldViewport.offsetX) / oldViewport.scale
		val canvasY = (mouseY - oldViewport.offsetY) / oldViewport.scale
		val nextZoom = CanvasNavigation.wheelZoom(camera.zoom, wheelDelta)
		if (nextZoom == camera.zoom) return
		val centered = computeEditorViewport(model, viewSize, nextZoom, camera.panX, camera.panY)
		val nextPanX = camera.panX + mouseX - (centered.offsetX + canvasX * centered.scale)
		val nextPanY = camera.panY + mouseY - (centered.offsetY + canvasY * centered.scale)
		// Kept local while the wheel turns, as a pan is while it drags: writing the camera into the document on
		// every notch recomposes every dock panel (the hierarchy tree most of all) once per notch.
		camera.setCamera(nextZoom, nextPanX, nextPanY, dirty = true, gpu = previewGpu, compositedActive = isCameraComposited())
		syncEditorViewport()
		notePendingCamera()
	}

	// Vsync-driven frame pump. Cubism conflates requests while busy, so the newest
	// parameters are rendered next without building latency in a callback queue.
	// Animated previews read the latest camera each frame. Restarting their pump for
	// every pointer move stalls rendering and makes panning visibly trail the cursor.
	// A live simulation needs frames like physics does, paused or not.
	val physicsLive = canvasState.previewPhysicsActive || canvasState.simulationPreviewId != null
	// A continuous pump (playing, or paused physics) reads the latest camera and pose each frame. Restarting
	// it for every pan step or slider sample re-requests a frame out of pace and makes a drag stutter.
	val parameterScrubActive = viewModel.parameterScrubActive
	val continuousPump = canvasState.animationEnabled || physicsLive || parameterScrubActive
	val pausedPoseKey = if (continuousPump) Unit else listOf(
		if (layoutMotionPose) canvasState.previewParameterValues else canvasState.parameterValues,
		canvasState.layerVisibility,
		canvasState.deformerVisibility,
		canvasState.drawOrderOverrides,
	)
	// The preview's own cap paces the pump, by default none: every display refresh asks for a frame. Physics
	// steps at the project's rate whatever this is, interpolating between its steps.
	val pumpInterval = frameIntervalNanos(previewFrameRate)
	// The window whose Skia context this preview draws in; the frame's texture lives there.
	fun selectedReference() = shownReferences().firstOrNull { it.first.id == viewModel.uiState.value.forCanvas(canvasId).selectedReferenceId }?.first
	fun editableSelectedReference() = selectedReference()?.takeUnless { it.locked }
	fun referenceAt(at: Offset): io.github.psd2live.document.scene.SceneReferenceNode? {
		val viewport = currentViewportFor(viewSize)
		return pickCanvasReference(shownReferences().map { it.first }, at, viewport) {
			editor.layerCandidates(at, viewport).isNotEmpty()
		}
	}

	// Read where the canvas draws: each requested frame redraws it, and the draw runs the GPU work first. Not while
	// the window composites the canvas's frame under its picture ([previewHole]): a frame then draws nothing here.
	val previewTick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
	val previewHoleHolder = remember { PreviewHoleHolder() }
	DisposableEffect(renderKey, previewGpu) {
		onDispose {
			setPreviewHoleActive(false)
			previewHoleHolder.hide(previewGpu, renderKey)
		}
	}
	val interactiveActive = mode == CanvasMode.PREVIEW && viewModel.previewInteractiveEnabled &&
		previewBackend == io.github.psd2live.core.PreviewBackend.P2LRT && !canvasState.meshOnly
	var interactivePointerDown by remember { mutableStateOf(false) }
	var interactiveMiddlePanning by remember { mutableStateOf(false) }
	var interactiveLastCanvasPos by remember { mutableStateOf(Offset.Zero) }
	var interactiveHoverScreen by remember { mutableStateOf<Offset?>(null) }
	var interactiveBrushAdjustAnchor by remember { mutableStateOf<Offset?>(null) }
	var interactiveBrushAdjustStartRadius by remember { mutableStateOf(0f) }
	val runtimeSimulates = previewBackend == io.github.psd2live.core.PreviewBackend.P2LRT && (previewAdvanced || interactiveActive) &&
		canvasState.previewPhysicsActive
	val scrubNeedsPump = parameterScrubActive && !physicsLive && !canvasState.animationEnabled
	val currentViewSize by rememberUpdatedState(viewSize)
	val hasViewSize = viewSize.width > 0 && viewSize.height > 0
	// Keep `viewSize` out of LaunchedEffect keys: dragging any dock splitter updates `viewSize` on every pixel, which
	// would cancel in-flight `awaitFrame()` calls and collapse Preview FPS during panel resizing.
	LaunchedEffect(renderKey, mode, previewModel, canvasState.animationEnabled, canvasState.mouseTrackingEnabled, hasViewSize, pausedPoseKey, pumpInterval, physicsLive, scrubNeedsPump, previewBackend, previewAdvanced, previewGpu, runtimeSimulates, interactiveActive) {
		if (previewModel != null && hasViewSize) {
			if (mode == CanvasMode.PREVIEW) {
				val softwarePreviewFallback = previewGpu == null || !previewGpu.gl33Supported
				fun requestFrame(deltaTime: Float, frameNanos: Long) {
					val sz = currentViewSize
					if (sz.width <= 0 || sz.height <= 0) return
					val sdkVp = camera.cubismViewport(previewModel, sz.width, sz.height)
					viewModel.requestSdkFrame(
						sz.width,
						sz.height,
						sdkVp.scale,
						sdkVp.offsetX,
						sdkVp.offsetY,
						deltaTime,
						frameNanos,
						viewId = renderKey,
						gpu = previewGpu,
					)
					if (!previewHole.get()) previewTick.intValue++
					if (softwarePreviewFallback && frameFlow.value == null) {
						val measured = fpsCounter.record(System.nanoTime())
						if (measured != null) camera.setFps(measured, previewGpu, compositedActive = false)
					}
				}
				// The window's own frames, not Compose's: a waiter on Compose's clock has it draw the whole window
				// every frame. On the immediate EDT dispatcher, the frame request runs at the start of that frame.
				suspend fun frame(): Long = previewGpu?.awaitFrame() ?: withFrameNanos { it }
				withContext(Dispatchers.Main.immediate) {
				if (canvasState.animationEnabled || scrubNeedsPump || interactiveActive) {
					var previousFrameNanos = 0L
					val pacer = FramePacer(pumpInterval)
					while (isActive) {
						val frameNanos = frame()
						if (!pacer.due(frameNanos)) continue
						val deltaTime = if (previousFrameNanos == 0L) {
							1f / 60f
						} else {
							((frameNanos - previousFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.1f)
						}
						previousFrameNanos = frameNanos
						requestFrame(if (canvasState.animationEnabled || interactiveActive) deltaTime else 0f, frameNanos)
					}
				} else if (physicsLive) {
					// Paused with physics on: the pose the user sets swings it, so render until it comes to rest.
					// At rest the motion clock keeps stepping physics without frames; a slider edit, camera move,
					// or pointer moves it again, and this wakes on that without rendering in between.
					val started = System.nanoTime()
					val pacer = FramePacer(pumpInterval)
					var lastPose = viewModel.state.value.previewPanelState().parameterValues
					var lastCameraVersion = camera.version
					var lastScrubVersion = viewModel.parameterScrubVersion
					var lastHiddenDrawables = viewModel.state.value.forCanvas(canvasId).nativePreviewVisibility.hiddenDrawableIds
					var lastDrawOrders = viewModel.state.value.forCanvas(canvasId).nativePreviewVisibility.drawableDrawOrders
					while (isActive) {
						// p2lrt's advanced mode simulates on its own clock: it never reports rest, so it keeps rendering.
						while (isActive && !runtimeSimulates && !viewModel.parameterScrubActive && System.nanoTime() - started > PAUSED_PHYSICS_WARMUP_NANOS && viewModel.previewSettled &&
							System.nanoTime() - lastPointerActivityNanos.get() > PAUSED_TRACKING_SETTLE_NANOS) {
							val snap = viewModel.state.value
							val pose = snap.previewPanelState().parameterValues
							if (pose != lastPose) { lastPose = pose; break }
							if (camera.version != lastCameraVersion) { lastCameraVersion = camera.version; break }
							if (viewModel.parameterScrubVersion != lastScrubVersion) { lastScrubVersion = viewModel.parameterScrubVersion; break }
							val visNow = snap.forCanvas(canvasId).nativePreviewVisibility
							if (visNow.hiddenDrawableIds != lastHiddenDrawables) { lastHiddenDrawables = visNow.hiddenDrawableIds; break }
							if (visNow.drawableDrawOrders != lastDrawOrders) { lastDrawOrders = visNow.drawableDrawOrders; break }
							delay(PAUSED_PHYSICS_POLL_MILLIS)
						}
						lastCameraVersion = camera.version
						lastScrubVersion = viewModel.parameterScrubVersion
						val visNow = viewModel.state.value.forCanvas(canvasId).nativePreviewVisibility
						lastHiddenDrawables = visNow.hiddenDrawableIds
						lastDrawOrders = visNow.drawableDrawOrders
						val frameNanos = frame()
						if (!pacer.due(frameNanos)) continue
						requestFrame(0f, frameNanos)
					}
				} else {
					var lastCameraVersion = camera.version
					requestFrame(0f, System.nanoTime())
					// Pausing stops the motion, not the follow or camera navigation: Cubism applies the pointer's
					// look offsets without advancing the clock, and panning/zooming while paused needs immediate
					// frames without restarting this coroutine. Sleeping on channels keeps an untouched preview idle.
					while (isActive) {
						if (camera.version == lastCameraVersion) {
							select<Unit> {
								camera.cameraActivity.onReceive { }
								if (canvasState.mouseTrackingEnabled) {
									pointerActivity.onReceive { }
								}
							}
						}
						val pacer = FramePacer(pumpInterval)
						while (isActive) {
							val cameraChanged = camera.version != lastCameraVersion
							val trackingActive = canvasState.mouseTrackingEnabled &&
								System.nanoTime() - lastPointerActivityNanos.get() <= PAUSED_TRACKING_SETTLE_NANOS
							if (!cameraChanged && !trackingActive) break
							val frameNanos = frame()
							if (!cameraChanged && !pacer.due(frameNanos)) continue
							lastCameraVersion = camera.version
							requestFrame(0f, frameNanos)
						}
					}
				}
				}
			}
		}
	}

	// One canvas command, from a key press, a wheel notch ([wheel]) or a button click. False lets the input
	// through: a key to the views behind the canvas, a wheel notch to the zoom.
	// Guides: dragged out of the rulers, moved by dragging, removed by dragging them back onto a ruler. The press
	// and the moves only touch [guideDrag]; the release saves the guides once.
	val guidesShown = mode == CanvasMode.EDIT && previewModel != null && aids.showGuides
	val shownGuides = viewModel.canvasGuides(canvasState)
	val rulerPx = CANVAS_RULER_WIDTH.value * density
	// A guide on the artwork is taken only by the selection tools, unmodified and off the editor's own handles:
	// a brush, a creation tool, Paint mode or a Shift/Alt gesture keeps the press however near a guide it lands.
	fun guidesGrabbable(shift: Boolean, alt: Boolean): Boolean = !aids.guidesLocked && !shift && !alt &&
		editor.hierarchyMode != EditHierarchyMode.PAINT &&
		(editor.tool in io.github.psd2live.ui.SELECTION_TOOLS || editor.tool == io.github.psd2live.ui.CanvasTool.TRANSFORM) &&
		!editor.hoversHandle()
	fun guidePosition(at: Offset, vertical: Boolean, viewport: io.github.psd2live.document.CanvasViewport): Float {
		val raw = if (vertical) viewport.canvasX(at.x) else viewport.canvasY(at.y)
		if (!aids.snap || !aids.showGrid) return raw
		val line = io.github.psd2live.ui.CanvasGrid.nearest(raw, aids.gridSpacing, aids.gridSubdivisions, viewport.scale / density)
		val tolerance = (io.github.psd2live.ui.CanvasSnap.SCREEN_TOLERANCE * density / viewport.scale).toFloat()
		return if (kotlin.math.abs(line - raw) <= tolerance) line else raw
	}
	fun guideAt(at: Offset, viewport: io.github.psd2live.document.CanvasViewport): io.github.psd2live.project.CanvasGuide? =
		io.github.psd2live.ui.CanvasGuides.hit(shownGuides, viewport.canvasX(at.x), viewport.canvasY(at.y),
			(GUIDE_HIT_DP * density / viewport.scale).toFloat())
	fun guidePress(at: Offset, shift: Boolean, alt: Boolean): Boolean {
		if (!guidesShown) return false
		val onTop = at.y < rulerPx
		val onLeft = at.x < rulerPx
		val viewport = currentViewportFor(viewSize)
		val guides = shownGuides
		if (onTop || onLeft) {
			// The top ruler gives a horizontal guide and the left one a vertical guide; the corner neither.
			if (!(onTop && onLeft) && !aids.guidesLocked && guides.size < io.github.psd2live.ui.CanvasGuides.MAX_GUIDES) {
				val vertical = onLeft
				guideDrag.draft = io.github.psd2live.project.CanvasGuide(io.github.psd2live.ui.CanvasGuides.nextId(guides), vertical,
					guidePosition(at, vertical, viewport))
				guideDrag.overRuler = true
			}
			return true
		}
		if (!guidesGrabbable(shift, alt)) return false
		val hit = guideAt(at, viewport) ?: return false
		guideDrag.draft = hit
		guideDrag.overRuler = false
		return true
	}
	fun guideMove(at: Offset, shift: Boolean, alt: Boolean): Boolean {
		val draft = guideDrag.draft
		if (draft == null) {
			guideDrag.hovered = if (guidesShown && guidesGrabbable(shift, alt) && at.x >= rulerPx && at.y >= rulerPx)
				guideAt(at, currentViewportFor(viewSize)) else null
			return false
		}
		guideDrag.draft = draft.copy(position = guidePosition(at, draft.vertical, currentViewportFor(viewSize)))
		guideDrag.overRuler = (if (draft.vertical) at.x < rulerPx else at.y < rulerPx) ||
			at.x > viewSize.width || at.y > viewSize.height
		return true
	}
	fun guideRelease(): Boolean {
		val draft = guideDrag.draft ?: return false
		val remove = guideDrag.overRuler
		guideDrag.draft = null
		guideDrag.overRuler = false
		val guides = shownGuides
		viewModel.setCanvasGuides(if (remove) guides.filterNot { it.id == draft.id } else io.github.psd2live.ui.CanvasGuides.put(guides, draft))
		return true
	}
	// With snapping on, a point the editor drags is drawn to the grid and the guides it nears; the pointer itself,
	// and so every hit test and hover, stays where it is. Paint strokes and the deform brushes never snap: a stroke
	// bent onto a grid line is not what was drawn.
	fun snapPoint(at: Offset): Offset {
		if (mode != CanvasMode.EDIT || !aids.snaps || editor.hierarchyMode == EditHierarchyMode.PAINT ||
			editor.tool in io.github.psd2live.ui.DEFORM_BRUSH_TOOLS) return at
		val viewport = currentViewportFor(viewSize)
		val grid: ((Float) -> Float)? = if (!aids.showGrid) null else { value ->
			io.github.psd2live.ui.CanvasGrid.nearest(value, aids.gridSpacing, aids.gridSubdivisions, viewport.scale / density)
		}
		val (x, y) = io.github.psd2live.ui.CanvasSnap.snap(viewport.canvasX(at.x), viewport.canvasY(at.y),
			if (aids.showGuides) shownGuides else emptyList(), grid,
			(io.github.psd2live.ui.CanvasSnap.SCREEN_TOLERANCE * density / viewport.scale).toFloat())
		return Offset(viewport.x(x).toFloat(), (viewport.offsetY + y * viewport.scale).toFloat())
	}
	val snapsPoints = mode == CanvasMode.EDIT && previewModel != null && aids.snaps
	androidx.compose.runtime.SideEffect { editor.snapScreenPoint = if (snapsPoints) ::snapPoint else null }
	DisposableEffect(editor) { onDispose { editor.snapScreenPoint = null } }

	fun runCanvasCommand(action: ShortcutAction, shift: Boolean, wheel: Boolean): Boolean = runCanvasViewportCommand(
		action = action, shift = shift, wheel = wheel, mode = mode, canvasId = canvasId,
		previewModel = previewModel, canvasState = canvasState, viewOptions = viewOptions,
		viewModel = viewModel, editor = editor, interactiveActive = interactiveActive,
		pieMenuController = pieMenuController, showContextMenu = showContextMenu,
		setShowContextMenu = { showContextMenu = it }, clearPieTriggerKey = { pieTriggerKey = null },
		referenceInteraction = referenceInteraction, selectedReference = ::selectedReference,
		frameSelection = ::frameSelection, resetCamera = ::resetCamera,
		notePendingCamera = ::notePendingCamera, persistCamera = ::persistCamera,
	)

	fun pieSlicesFor(kind: CanvasPieMenuKind): List<PieMenuSlice> = pieSlicesForCanvas(
		kind = kind, mode = mode, canvasId = canvasId, inEditMode = inEditMode, showMesh = showMesh, viewOptions = viewOptions,
		viewModel = viewModel, editor = editor, resetCamera = ::resetCamera,
	)

	fun resolveCanvasCursor(): Cursor {
		val activeReference = if (mode == CanvasMode.EDIT) editableSelectedReference() else null
		return when {
			(guideDrag.draft ?: guideDrag.hovered) != null -> Cursor.getPredefinedCursor(
				if ((guideDrag.draft ?: guideDrag.hovered)!!.vertical) Cursor.E_RESIZE_CURSOR else Cursor.N_RESIZE_CURSOR,
			)
			camera.isDragging && camera.zoomDragAnchor != null -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
			camera.isDragging -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
			activeReference != null -> io.github.psd2live.ui.CanvasCursors.transform(
				if (referenceInteraction.active) referenceInteraction.activeHandle else referenceInteraction.hovered,
				activeReference.rotation,
			)
			mode == CanvasMode.EDIT -> editor.activeCursor()
			else -> Cursor.getDefaultCursor()
		}
	}
	fun syncCursor() {
		if (mode == CanvasMode.EDIT && editor.hasCoalescedHover) return
		val next = resolveCanvasCursor()
		if (hoverCursorState.value !== next) hoverCursorState.value = next
	}
	DisposableEffect(editor, mode) {
		if (mode == CanvasMode.EDIT) editor.onHoverFlushed = ::syncCursor
		onDispose { if (editor.onHoverFlushed != null) editor.onHoverFlushed = null }
	}
	LaunchedEffect(
		mode,
		editor.tool,
		editor.hierarchyMode,
		editor.space,
		editor.altHeldVersion,
		editor.inGesture,
		canvasState.selectedReferenceId,
		layoutReferences,
		viewOptions.showReference,
		pinnedAwayImages,
	) {
		syncCursor()
	}

	CanvasCursorHost(
		cursorState = hoverCursorState,
		modifier = modifier.fillMaxSize(),
	) {
	Box(
		modifier = Modifier
			.fillMaxSize()
			.tutorialTarget(TutorialTargetId.CANVAS_VIEWPORT)
			// clipToBounds() is a graphics layer. On a dock resize that layer's picture keeps the
			// previous window position until something else invalidates it, so mesh points stay
			// behind while the artwork moves. A draw-time clip follows layout immediately.
			.drawWithContent { clipRect { this@drawWithContent.drawContent() } }
			.background(colors.windowBackground)
			.focusRequester(focusRequester)
			.onFocusChanged {
                if (it.hasFocus) viewModel.focusCanvas(canvasId)
                else {
                    clearLatchStates()
                    camera.temporarySelectButton = null
                    camera.brushAdjustButton = null
                    if (interactiveMiddlePanning) {
                        interactiveMiddlePanning = false
                        if (interactiveActive) {
                            viewModel.sendInteractiveCommand(io.github.psd2live.core.PreviewInteractiveCommand.CanvasPanEnd, renderKey)
                        }
                    }
                    camera.endDrag(previewGpu, isCameraComposited())
                    persistCamera()
                    if (mode == CanvasMode.EDIT) {
                        editor.altHeld = false
                        editor.space = false
                        if (editor.inGesture) editor.cancel()
                        if (editor.adjustingBrush) editor.endBrushAdjust(cancel = false)
                    }
                    syncCursor()
                }
            }
			.focusable()
			.onSizeChanged { nextSize ->
				if (viewSize != nextSize) {
					viewSize = nextSize
					lastTrackingPos[0] = null
					camera.notifyViewportSizeChanged()
				}
			}
			.onGloballyPositioned { coordinates ->
				val origin = coordinates.positionInRoot()
				if (origin != canvasOrigin) canvasOrigin = origin
			}
			.onKeyEvent { event ->
                try {
                // Match release by the physical key even if modifiers changed while it was held.
                if (event.type == KeyEventType.KeyUp && event.key == pieTriggerKey) {
                    pieTriggerKey = null
                    val openKind = pieMenuController.active?.kind
                    val chosen = pieMenuController.onTriggerKeyUp()
                    if (openKind != null && chosen != null) {
                        pieSlicesFor(openKind).getOrNull(chosen)?.takeIf { it.enabled }?.onSelect?.invoke()
                    }
                    return@onKeyEvent true
                }
                if (event.type == KeyEventType.KeyUp && event.key == temporarySelectKey) {
                    temporarySelectKey = null
                    editor.endTemporarySelection()
                    return@onKeyEvent true
                }
                if (event.type == KeyEventType.KeyUp && event.key == springLoadedKey) {
                    val latchedAction = springLoadedAction
                    springLoadedKey = null
                    springLoadedAction = null
                    if (latchedAction != null) {
                        editor.onSpringLoadedKeyUp(latchedAction)
                    }
                    return@onKeyEvent true
                }

				// A capture in the settings panel owns the keyboard. The root handler already
				// swallowed the event, but stay inert anyway so nothing reaches the canvas
				// mid-recording.
				if (canvasState.keyCapture != null) return@onKeyEvent false
				// The pan latch and its release must outlive every gate below: it is a press /
				// release pair rather than a discrete command, and it stays live while an edit
				// commits. Space is deliberately not a bindable action.
				if (mode == CanvasMode.EDIT && previewModel != null && event.key == Key.Spacebar) {
					editor.space = event.type == KeyEventType.KeyDown
					return@onKeyEvent true
				}
				// Alt is a latch of the same kind: the pointer reports its modifiers only while it moves,
				// and the eyedropper pointer has to appear the moment Alt is held, not the moment the mouse
				// happens to twitch. Not consumed - Alt belongs to whatever else wants it too.
				if (mode == CanvasMode.EDIT && previewModel != null &&
					(event.key == Key.AltLeft || event.key == Key.AltRight)
				) {
					editor.altHeld = event.type == KeyEventType.KeyDown
					return@onKeyEvent false
				}
				val modeScope = editor.hierarchyMode.shortcutScope()
				val action = canvasState.keymap.match(event, modeScope)
					?: canvasState.keymap.match(event, ShortcutScope.CANVAS)
					?: return@onKeyEvent false
                if (action == ShortcutAction.PIE_MODE_MENU || action == ShortcutAction.PIE_VIEW_MENU) {
                    if (event.type == KeyEventType.KeyDown && mode == CanvasMode.EDIT && previewModel != null &&
                        !canvasState.workspaceEditBusy && !editor.busy
                    ) {
                        showContextMenu = false
                        editor.dismissPickMenu()
                        val kind = if (action == ShortcutAction.PIE_MODE_MENU) CanvasPieMenuKind.MODE_FOCUS else CanvasPieMenuKind.VIEW_OVERLAY
                        val center = editor.cursor ?: Offset(viewSize.width * 0.5f, viewSize.height * 0.5f)
                        if (pieMenuController.onTriggerKeyDown(kind, center)) {
                            pieTriggerKey = if (pieMenuController.active != null) event.key else null
                        }
                    }
                    return@onKeyEvent true
                }
                if (action == ShortcutAction.TEMPORARY_SELECT) {
                    if (event.type == KeyEventType.KeyDown && mode == CanvasMode.EDIT &&
                        !canvasState.workspaceEditBusy && editor.beginTemporarySelection()) temporarySelectKey = event.key
                    return@onKeyEvent true
                }
                if (action in io.github.psd2live.ui.SPRING_LOADED_ACTIONS && mode == CanvasMode.EDIT && previewModel != null) {
                    if (event.type == KeyEventType.KeyDown && !canvasState.workspaceEditBusy && !editor.busy) {
                        if (editor.onSpringLoadedKeyDown(action)) {
                            springLoadedKey = event.key
                            springLoadedAction = action
                        }
                    }
                    return@onKeyEvent true
                }
                if (action == ShortcutAction.QUICK_PREVIEW) {
                    // Toggle on release so holding the key never flips repeatedly through both modes.
                    if (event.type == KeyEventType.KeyUp) runCanvasCommand(action, shift = false, wheel = false)
                    return@onKeyEvent true
                }
				// The camera commands' releases are swallowed with their presses.
				if (event.type != KeyEventType.KeyDown)
					return@onKeyEvent action == ShortcutAction.FRAME_VIEW || action == ShortcutAction.RESET_CAMERA
				runCanvasCommand(action, event.isShiftPressed, wheel = false)
                } finally {
                    syncCursor()
                }
			}
			.onPointerEvent(PointerEventType.Press) { event ->
                try {
				if (
					mode == CanvasMode.EDIT &&
						viewModel.interior.poseTarget != null &&
						!viewModel.interior.mouse
				) {
					viewModel.interior.stopTrial()
					event.changes.forEach { it.consume() }
					return@onPointerEvent
				}


				if (viewModel.state.value.activeCanvas.id != canvasId) {
					viewModel.focusCanvas(canvasId)
				}
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
                // The floating bars and rails consume the presses that land on them (canvasChrome), whatever
                // their size at the moment; the strips along the top and bottom edge stay out of reach.
                if(change.isConsumed) return@onPointerEvent
                if (timelineSkeleton && event.button == PointerButton.Primary && event.keyboardModifiers.isAltPressed &&
                    !canvasState.workspaceEditBusy && !canvasState.isBusy && editor.beginPose(change.position, currentViewportFor(viewSize))) {
                    focusRequester.requestFocus()
                    change.consume()
                    return@onPointerEvent
                }
                if (mode == CanvasMode.EDIT && event.button == PointerButton.Primary && !editor.space && !editor.inGesture &&
                    !referenceInteraction.active &&
                    guidePress(change.position, event.keyboardModifiers.isShiftPressed, event.keyboardModifiers.isAltPressed)) {
                    focusRequester.requestFocus()
                    change.consume(); return@onPointerEvent
                }
                if (mode == CanvasMode.EDIT && referenceInteraction.active) {
                    if (event.button == PointerButton.Primary) referenceInteraction.cancel()
                    else { change.consume(); return@onPointerEvent }
                }
                if(mode == CanvasMode.EDIT && previewModel != null) {
                    val p=change.position/density
                    if(p.y<40f || p.y>viewSize.height/density-25f) return@onPointerEvent
                }
                focusRequester.requestFocus()
                if (mode == CanvasMode.EDIT) editor.altHeld = event.keyboardModifiers.isAltPressed
                // The press as a binding: a drag gesture it starts, or a command a click of it fires.
                val pressed = buttonBindingOf(event.button, event.keyboardModifiers)
                val gesture = if (canvasState.keyCapture == null) canvasState.keymap.gesture(pressed) else null
                // Photoshop parity: Alt + right-drag retunes the brush — right/left grows/shrinks the radius,
                // down/up hardens/softens, and the Shift variant takes the tip's third parameter. The modifiers
                // are latched by the editor, so releasing them mid-drag neither aborts the gesture nor changes
                // what it is doing.
                // A press of the button already latched means its release never reached us; the stale gesture
                // would otherwise refuse the new one and keep steering the old axis from the old anchor.
                if (interactiveBrushAdjustAnchor != null && (event.button == camera.brushAdjustButton || camera.brushAdjustButton == null)) {
                    camera.brushAdjustButton = null
                    interactiveBrushAdjustAnchor = null
                }
                if (interactiveActive && previewModel != null &&
                    (gesture == ShortcutAction.BRUSH_ADJUST_DRAG || gesture == ShortcutAction.BRUSH_ADJUST_ALT_DRAG) &&
                    !interactivePointerDown
                ) {
                    interactiveBrushAdjustAnchor = change.position
                    interactiveBrushAdjustStartRadius = viewModel.previewInteractiveGrabRadius
                    camera.brushAdjustButton = event.button
                    change.consume(); return@onPointerEvent
                }
                if (mode == CanvasMode.EDIT && editor.adjustingBrush && (event.button == camera.brushAdjustButton || camera.brushAdjustButton == null)) {
                    camera.brushAdjustButton = null
                    editor.endBrushAdjust(cancel = false)
                }
                if (mode == CanvasMode.EDIT && previewModel != null &&
                    (gesture == ShortcutAction.BRUSH_ADJUST_DRAG || gesture == ShortcutAction.BRUSH_ADJUST_ALT_DRAG) &&
                    !camera.isDragging && !editor.inGesture &&
                    editor.beginBrushAdjust(change.position, shift = gesture == ShortcutAction.BRUSH_ADJUST_ALT_DRAG)
                ) {
                    camera.brushAdjustButton = event.button
                    showContextMenu = false
                    change.consume(); return@onPointerEvent
                }
                // The pan gesture (the middle button by default) or Space + left drag pans; the zoom gesture
                // zooms about the press point as the pointer moves up and down.
                if (gesture == ShortcutAction.ZOOM_DRAG || CanvasNavigation.pans(gesture, event.button, mode == CanvasMode.EDIT && editor.space)) {
                    val isZoom = gesture == ShortcutAction.ZOOM_DRAG
                    interactiveMiddlePanning = !isZoom && event.button == PointerButton.Tertiary
                    camera.beginDrag(
                        pos = change.position,
                        zoomAnchor = if (isZoom) change.position else null,
                        gpu = previewGpu,
                        compositedActive = isCameraComposited(),
                    )
                    change.consume()
                    return@onPointerEvent
                }
                // A button bound to a canvas command fires it before the right press can open a menu: the binding
                // wins and the menu below is only the fallback, as on the atlas page. A held temporary selection
                // lasts until that button's release.
                val mouseScope = editor.hierarchyMode.shortcutScope()
                val command = if (canvasState.keyCapture == null) {
                    canvasState.keymap.mouseCommand(pressed, mouseScope)
                        ?: canvasState.keymap.mouseCommand(pressed, ShortcutScope.CANVAS)
                } else null
                if (command == ShortcutAction.TEMPORARY_SELECT) {
                    if (mode == CanvasMode.EDIT && !canvasState.workspaceEditBusy && editor.beginTemporarySelection())
                        camera.temporarySelectButton = event.button
                    change.consume(); return@onPointerEvent
                }
                if (command != null && runCanvasCommand(command, event.keyboardModifiers.isShiftPressed, wheel = false)) {
                    change.consume(); return@onPointerEvent
                }
                // A right press that starts no gesture and fires no bound command opens the mode/tool context menu
                // (parameters + topology/paint actions).
                if (mode == CanvasMode.EDIT && previewModel != null && event.button == PointerButton.Secondary &&
                    gesture == null && !camera.isDragging && !editor.inGesture && !editor.adjustingBrush &&
                    viewModel.swingSession == null && (editableSelectedReference() != null || referenceAt(change.position) != null || canvasContextMenuHasContent(editor))
                ) {
                    if (mode == CanvasMode.EDIT && editor.tool == CanvasTool.ARTMESH_SPLIT && editor.splitSession?.drawingCurve == true) {
                        editor.splitSession?.finishCurrentCurve()
                        change.consume()
                        return@onPointerEvent
                    }
                    referenceAt(change.position)?.let { viewModel.selectReference(it.id, canvasId, canvasState.activeWorkspace.id) }
                    contextMenuOffset = change.position
                    showContextMenu = true
                    change.consume()
                    return@onPointerEvent
                }
                if (mode == CanvasMode.EDIT && previewModel != null && event.button == PointerButton.Primary) {
                    if (showContextMenu) {
                        showContextMenu = false
                        change.consume()
                        return@onPointerEvent
                    }
                    if (!canvasState.workspaceEditBusy && !canvasState.isBusy) {
                        val viewport = currentViewportFor(viewSize)
                        val selected = selectedReference()
                        if (selected != null && referenceInteraction.press(selected, viewport, change.position, referenceHandles)) {
                            change.consume(); return@onPointerEvent
                        }
                        val picked = if (editor.objectMode) referenceAt(change.position) else null
                        if (picked != null && referenceInteraction.press(picked, viewport, change.position, referenceHandles)) {
                            viewModel.selectReference(picked.id, canvasId, canvasState.activeWorkspace.id)
                            change.consume(); return@onPointerEvent
                        }
                        if (selected != null) viewModel.selectReference(null, canvasId, canvasState.activeWorkspace.id)
                    }
                    var handled = false
                    val noMods = !event.keyboardModifiers.isShiftPressed && !event.keyboardModifiers.isAltPressed && !event.keyboardModifiers.isPrimaryPressed
                    val nowMs = System.currentTimeMillis()
                    val isDoubleClick = noMods && !editor.space &&
                        nowMs - lastPrimaryClickTimeMs[0] in 1L..350L &&
                        (change.position - lastPrimaryClickPos[0]).getDistance() <= 8f * density
                    if (isDoubleClick) {
                        lastPrimaryClickTimeMs[0] = 0L
                        editorGuard {
                            editor.doubleClick(change.position, computeViewport(previewModel, viewSize.width, viewSize.height))
                        }
                        // Unambiguous double-click: ALWAYS consume after doubleClick(), never fall through to press().
                        change.consume()
                        return@onPointerEvent
                    } else if (noMods && !editor.space) {
                        lastPrimaryClickTimeMs[0] = nowMs
                        lastPrimaryClickPos[0] = change.position
                    } else {
                        lastPrimaryClickTimeMs[0] = 0L
                    }
                    editorGuard {
                        handled = editor.press(change.position,computeViewport(previewModel,viewSize.width,viewSize.height),event.keyboardModifiers.isShiftPressed,event.keyboardModifiers.isAltPressed,event.keyboardModifiers.isPrimaryPressed)
                    }
                    if (handled) {
                        change.consume(); return@onPointerEvent
                    }
                }
				if (event.button == PointerButton.Primary && interactiveActive && previewModel != null && !event.keyboardModifiers.isAltPressed) {
					val vp = currentViewportFor(viewSize)
					val cx = vp.canvasX(change.position.x)
					val cy = vp.canvasY(change.position.y)
					interactivePointerDown = true
					interactiveLastCanvasPos = Offset(cx, cy)
					interactiveHoverScreen = change.position
					viewModel.sendInteractiveCommand(
						io.github.psd2live.core.PreviewInteractiveCommand.Press(
							cx, cy, viewModel.previewInteractiveTool, viewModel.previewInteractiveGrabRadius,
						),
						renderKey,
					)
					change.consume()
					return@onPointerEvent
				}
				if (event.button == PointerButton.Primary) {
					camera.beginDrag(
						pos = change.position,
						zoomAnchor = null,
						gpu = previewGpu,
						compositedActive = isCameraComposited(),
					)
					// Pressing deliberately leaves the look alone. It used to hand the pointer back
					// to the idle pose, which snapped the character's head to neutral on every click
					// and on the first frame of every pan; the follow already freezes on its own
					// while a drag is in flight, and Exit is what returns the pose to rest.
				}
                } finally {
                    syncCursor()
                }
			}
			.onPointerEvent(PointerEventType.Release) { event ->
                try {
				val change = event.changes.firstOrNull()
                if (timelineSkeleton && editor.poseDrag != null && !event.buttons.isPrimaryPressed) {
                    editor.endPose()
                    change?.consume()
                    return@onPointerEvent
                }
                if (event.button == PointerButton.Primary && guideRelease()) {
                    change?.consume()
                    return@onPointerEvent
                }
                if (mode == CanvasMode.EDIT && event.button == PointerButton.Primary && referenceInteraction.active) {
                    referenceInteraction.release()?.let { viewModel.placeReference(it.id, it.rect, it.rotation) }
                    change?.consume()
                    return@onPointerEvent
                }
                if (interactiveBrushAdjustAnchor != null &&
                    (event.button == camera.brushAdjustButton || !event.buttons.areAnyPressed)
                ) {
                    camera.brushAdjustButton = null
                    interactiveBrushAdjustAnchor = null
                    change?.consume()
                    return@onPointerEvent
                }
                // Must be tested before the consumed check below, and the button test is load-bearing: a release of
                // another button during an adjustment has to fall through to the pan-end block, otherwise
                // camera.isDragging stays true and the canvas pans forever.
                // Alt-modified releases can arrive without the button that was pressed, so a release that leaves no
                // button held ends the adjustment as well.
                if (mode == CanvasMode.EDIT && editor.adjustingBrush &&
                    (event.button == camera.brushAdjustButton || !event.buttons.areAnyPressed)
                ) {
                    camera.brushAdjustButton = null
                    editor.endBrushAdjust(cancel = false)
                    return@onPointerEvent
                }
                if (camera.temporarySelectButton != null && event.button == camera.temporarySelectButton) {
                    camera.temporarySelectButton = null
                    editor.endTemporarySelection()
                    return@onPointerEvent
                }
                if(change?.isConsumed==true && (mode != CanvasMode.EDIT || !editor.inGesture) && !camera.isDragging) return@onPointerEvent
                if(mode == CanvasMode.EDIT && previewModel != null && event.button == PointerButton.Primary && !camera.isDragging) {
                    editorGuard {
                        editor.release()
                        editor.finishSelection(computeViewport(previewModel,viewSize.width,viewSize.height))
                    }
                    return@onPointerEvent
                }
                if (interactiveActive && interactivePointerDown && event.button == PointerButton.Primary && previewModel != null) {
                    interactivePointerDown = false
                    val vp = currentViewportFor(viewSize)
                    val pos = change?.position
                    val cx = if (pos != null) vp.canvasX(pos.x) else interactiveLastCanvasPos.x
                    val cy = if (pos != null) vp.canvasY(pos.y) else interactiveLastCanvasPos.y
                    viewModel.sendInteractiveCommand(io.github.psd2live.core.PreviewInteractiveCommand.Release(cx, cy), renderKey)
                    change?.consume()
                    return@onPointerEvent
                }
                // A click on the preview, not a drag: hit-test it as the runtime would, to check the hit areas.
                if (mode == CanvasMode.PREVIEW && camera.isDragging && camera.zoomDragAnchor == null && event.button == PointerButton.Primary &&
                    change != null && (change.position - camera.dragStartPos).getDistance() <= HIT_CLICK_SLOP * density && previewModel != null &&
                    canvasState.rigEdits.hitAreas.isNotEmpty()) {
                    val viewport = currentViewportFor(viewSize)
                    val geometry = RigCanvasSupport.evaluate(previewModel, informationPose(frameFlow.value))
                    hitShown = viewModel.previewHitTest(previewModel, geometry, viewport.canvasX(change.position.x),
                        -viewport.canvasY(change.position.y))
                }
                if (camera.endDrag(previewGpu, isCameraComposited())) {
                    if (interactiveMiddlePanning) {
                        interactiveMiddlePanning = false
                        if (interactiveActive) {
                            viewModel.sendInteractiveCommand(io.github.psd2live.core.PreviewInteractiveCommand.CanvasPanEnd, renderKey)
                        }
                    }
					persistCamera()
				}
                } finally {
                    syncCursor()
                }
			}
			.onPointerEvent(PointerEventType.Exit) {
                try {
                // Releasing the right button outside the window may never route a Release back here.
				if (mode == CanvasMode.EDIT && editor.adjustingBrush) {
					camera.brushAdjustButton = null
					editor.endBrushAdjust(cancel = false)
				}
				if (mode == CanvasMode.EDIT) editor.clearHover()
				if (mode == CanvasMode.PREVIEW) {
					interactiveHoverScreen = null
					lastTrackingPos[0] = null
					viewModel.clearPointer(renderKey)
					// One last frame puts the pose back to neutral now that the look is gone.
					notePointerActivity()
				}
                } finally {
                    syncCursor()
                }
			}
			.onPointerEvent(PointerEventType.Move) { event ->
                try {
				if (
					mode == CanvasMode.EDIT &&
						viewModel.interior.acceptsMouse(canvasState) &&
						!editor.inGesture &&
						previewModel != null
				) {
					val effect =
						canvasState.rigEdits.interiorEffects.singleOrNull {
							it.target ==
								previewModel.rig.ownLayerIdByDrawableId.entries
									.firstOrNull { e -> e.value == canvasState.selectedLayerId }
									?.key || it.target == canvasState.selectedLayerId
						}
					val pointer = event.changes.firstOrNull()?.position
					if (effect != null && pointer != null && !event.changes.any { it.isConsumed }) {
						val q = viewModel.interior.neutralBounds
						if (q != null) {
							val v = currentViewportFor(viewSize)
							val local = canvasState.isolatedLayerId == canvasState.selectedLayerId
							val cx = if (local) v.x((q[0] + q[2]) / 2).toFloat() else viewSize.width * .5f
							val cy =
								if (local) v.yFromWorld((q[1] + q[3]) / 2).toFloat() else viewSize.height * .5f
							val w = if (local) ((q[2] - q[0]) * v.scale / 2).toFloat() else viewSize.width * .5f
							val h =
								if (local) ((q[3] - q[1]) * v.scale / 2).toFloat() else viewSize.height * .5f
							val rawX = ((pointer.x - cx) / maxOf(w, 1f)).coerceIn(-1f, 1f)
							val rawY = ((pointer.y - cy) / maxOf(h, 1f)).coerceIn(-1f, 1f)
							viewModel.interior.pointer(canvasState, effect, rawX, rawY)
						}
					}
				}


				val change = event.changes.firstOrNull() ?: return@onPointerEvent
                if (timelineSkeleton && editor.poseDrag != null) {
                    if (event.buttons.isPrimaryPressed) editor.dragPose(change.position, currentViewportFor(viewSize), event.keyboardModifiers.isShiftPressed)
                    else editor.endPose()
                    change.consume()
                    return@onPointerEvent
                }
                // The key latch misses a release that lands elsewhere (Alt+Tab, a swallowed key-up) and
                // would leave every paint tool picking; the pointer's own modifiers are the truth.
                if (mode == CanvasMode.EDIT) editor.altHeld = event.keyboardModifiers.isAltPressed
                if (mode == CanvasMode.EDIT && previewModel != null && !camera.isDragging) {
                    if (guideDrag.active && !event.buttons.isPrimaryPressed) guideRelease()
                    if (guideMove(change.position, event.keyboardModifiers.isShiftPressed, event.keyboardModifiers.isAltPressed)) {
                        change.consume(); return@onPointerEvent
                    }
                    if (referenceInteraction.active) {
                        if (!event.buttons.isPrimaryPressed) {
                            referenceInteraction.release()?.let { viewModel.placeReference(it.id, it.rect, it.rotation) }
                            change.consume(); return@onPointerEvent
                        }
                        referenceInteraction.move(change.position, event.keyboardModifiers.isShiftPressed, event.keyboardModifiers.isAltPressed, referenceHandles)
                        change.consume(); return@onPointerEvent
                    }
                    val editableSelected = editableSelectedReference()
                    referenceInteraction.hover(editableSelected, currentViewportFor(viewSize), change.position, referenceHandles)
                    if (editableSelected != null) { editor.clearHover(); return@onPointerEvent }
                    // The brush gesture takes over the pointer: skipping move() here is what keeps the outline
                    // parked at the press point, so the viewport stops feeding hover updates for the duration.
                    // A move with no button held after a missed release closes the gesture instead of
                    // retuning the brush from a stale anchor.
                    if (editor.adjustingBrush && !event.buttons.areAnyPressed) {
                        camera.brushAdjustButton = null
                        editor.endBrushAdjust(cancel = false)
                    }
                    editorGuard {
                        if (editor.adjustingBrush) editor.updateBrushAdjust(change.position)
                        else editor.move(
                            change.position,
                            computeViewport(previewModel, viewSize.width, viewSize.height),
                            event.keyboardModifiers.isShiftPressed,
                            event.keyboardModifiers.isAltPressed,
                            event.keyboardModifiers.isPrimaryPressed
                        )
                    }
                }
                if (camera.isDragging) {
					val delta = change.position - camera.lastDragPos
					val anchor = camera.zoomDragAnchor
					if (anchor != null) {
						// Up zooms in, as the wheel turned away does; one notch per ZOOM_DRAG_NOTCH_PX.
						if (delta.y != 0f) zoomAt(anchor.x, anchor.y, delta.y / (ZOOM_DRAG_NOTCH_PX * density))
					} else if (delta != Offset.Zero) {
						if (camera.panBy(delta.x.toDouble(), delta.y.toDouble(), previewGpu, isCameraComposited())) {
							syncEditorViewport()
							notePendingCamera()
						}
						if (interactiveMiddlePanning && interactiveActive && viewModel.previewInteractiveShakeInertia && previewModel != null) {
							val vp = currentViewportFor(viewSize)
							val invScale = 1f / vp.scale.toFloat().coerceAtLeast(1e-4f)
							viewModel.sendInteractiveCommand(
								io.github.psd2live.core.PreviewInteractiveCommand.CanvasPan(delta.x * invScale, delta.y * invScale),
								renderKey,
							)
						}
					}
					camera.lastDragPos = change.position
				}
				if (interactiveBrushAdjustAnchor != null) {
					val anchor = interactiveBrushAdjustAnchor!!
					if (!event.buttons.areAnyPressed) {
						camera.brushAdjustButton = null
						interactiveBrushAdjustAnchor = null
					} else {
						val dx = change.position.x - anchor.x
						val base = interactiveBrushAdjustStartRadius.coerceAtLeast(10f)
						val scaled = if (interactiveBrushAdjustStartRadius <= 1f && dx > 6f) {
							(dx * 0.6f).coerceIn(0f, 240f)
						} else {
							(base * 1.2f.pow(dx / 24f)).coerceIn(0f, 240f)
						}
						viewModel.previewInteractiveGrabRadius = if (scaled < 8f) 0f else scaled.roundToInt().toFloat()
					}
					change.consume()
					return@onPointerEvent
				}
				if (interactiveActive && previewModel != null && !camera.isDragging) {
					interactiveHoverScreen = change.position
					val vp = currentViewportFor(viewSize)
					val cx = vp.canvasX(change.position.x)
					val cy = vp.canvasY(change.position.y)
					if (interactivePointerDown) {
						if (!event.buttons.isPrimaryPressed) {
							interactivePointerDown = false
							viewModel.sendInteractiveCommand(io.github.psd2live.core.PreviewInteractiveCommand.Release(cx, cy), renderKey)
						} else {
							val dx = cx - interactiveLastCanvasPos.x
							val dy = cy - interactiveLastCanvasPos.y
							interactiveLastCanvasPos = Offset(cx, cy)
							viewModel.sendInteractiveCommand(
								io.github.psd2live.core.PreviewInteractiveCommand.Drag(cx, cy, dx, dy, viewModel.previewInteractiveTool),
								renderKey,
							)
						}
					} else {
						viewModel.sendInteractiveCommand(io.github.psd2live.core.PreviewInteractiveCommand.Hover(cx, cy), renderKey)
					}
				}
				if (!camera.isDragging && mode == CanvasMode.PREVIEW && canvasState.mouseTrackingEnabled && lastTrackingPos[0] != change.position) {
					lastTrackingPos[0] = change.position
					val normX = ((change.position.x - viewSize.width * 0.5f) / (viewSize.width * 0.5f).coerceAtLeast(1f)).coerceIn(-1f, 1f)
					val normY = ((change.position.y - viewSize.height * 0.5f) / (viewSize.height * 0.5f).coerceAtLeast(1f)).coerceIn(-1f, 1f)
					viewModel.updatePointer(normX, normY, renderKey)
					notePointerActivity()
				}
                } finally {
                    syncCursor()
                }
			}
			.onPointerEvent(PointerEventType.Scroll) { event ->
				val change = event.changes.firstOrNull() ?: return@onPointerEvent
				if (change.isConsumed) return@onPointerEvent
				// A wheel notch bound to a canvas command (Alt + wheel turns the brush by default) fires it; one
				// the command does not take keeps zooming below.
				val notch = wheelBindingOf(change.scrollDelta, event.keyboardModifiers)
				val wheelScope = editor.hierarchyMode.shortcutScope()
				val command = if (canvasState.keyCapture == null) {
					canvasState.keymap.mouseCommand(notch, wheelScope)
						?: canvasState.keymap.mouseCommand(notch, ShortcutScope.CANVAS)
				} else null
				if (command != null && command != ShortcutAction.TEMPORARY_SELECT &&
					runCanvasCommand(command, event.keyboardModifiers.isShiftPressed, wheel = true)
				) {
					change.consume()
					return@onPointerEvent
				}
				if (mode == CanvasMode.EDIT && editor.tool == CanvasTool.CREATE_WARP && !editor.warpCreateParentIsWarp()) {
					val delta = if (notch?.mouse == MouseInput.WHEEL_DOWN || notch?.mouse == MouseInput.WHEEL_RIGHT) -1 else 1
                    editor.warpCreateGridRows = (editor.warpCreateGridRows + delta).coerceIn(2, 20)
                    editor.warpCreateGridCols = (editor.warpCreateGridCols + delta).coerceIn(2, 20)
					change.consume()
					return@onPointerEvent
				}
				if (mode == CanvasMode.EDIT && (editor.inGesture || editor.adjustingBrush || referenceInteraction.active)) return@onPointerEvent
                // Compose turns Shift + wheel into a horizontal scroll; it zooms the same.
                val delta = if (change.scrollDelta.y != 0f) change.scrollDelta.y else change.scrollDelta.x
                zoomAt(change.position.x, change.position.y, delta)
			},
	) {
		val rulerLabelCache = remember { RulerLabelCache() }
		CanvasViewportArtLayer(
			mode = mode, canvasId = canvasId, viewModel = viewModel, canvasState = canvasState,
			previewModel = previewModel, editor = editor, viewOptions = viewOptions, aids = aids,
			background = background, checkerboardBrush = checkerboardBrush, solidBackground = solidBackground,
			colors = colors, typography = typography, camera = camera, viewSize = viewSize,
			canvasOrigin = canvasOrigin, canvasOriginState = canvasOriginState,
			previewGpu = previewGpu, awtWindow = awtWindow, gpuReady = gpuReady,
			editComposited = editComposited, gpuKey = gpuKey, renderKey = renderKey,
			onionKey = onionKey, simulationKey = simulationKey, ghostKey = ghostKey,
			cameraLiveVersion = cameraLiveVersion, artLiveVersion = artLiveVersion,
			observeLiveFallback = observeLiveFallback, referencesShown = referencesShown,
			shownReferences = ::shownReferences, referenceImage = ::referenceImage,
			currentViewportFor = currentViewportFor, computeViewport = ::computeViewport,
			allowSelectionChrome = allowSelectionChrome, filterSelectedOnly = filterSelectedOnly,
			dimUnselected = dimUnselected, dimUnselectedOpacity = dimUnselectedOpacity,
			showMesh = showMesh, showPreviewMesh = showPreviewMesh, showTexture = showTexture,
			showRotation = showRotation, showSelectionBounds = showSelectionBounds,
			showDeformPaths = showDeformPaths, previewWarpIds = previewWarpIds,
			previewRotationIds = previewRotationIds, frameFlow = frameFlow, previewTick = previewTick,
			previewHole = previewHole, setPreviewHoleActive = ::setPreviewHoleActive,
			previewHoleHolder = previewHoleHolder, snapshotGeometry = snapshotGeometry,
			simulated = simulated, simulationOverlay = simulationOverlay, onionFrame = onionFrame,
			drawnGeometry = drawnGeometry, simulationGhost = simulationGhost,
			guideCache = guideCache, guideLabels = guideLabels, guideLabelMeasurer = guideLabelMeasurer,
			artworkCache = artworkCache, snapshotArtworkCache = snapshotArtworkCache,
			editingPainter = editingPainter, paintSession = paintSession, paintUploaded = paintUploaded,
			sourcePixels = sourcePixels, sourceImages = sourceImages, layerDensity = layerDensity,
			informationPose = { informationPose(it) },
		)
		CanvasViewportChromeOverlay(
			mode = mode, canvasId = canvasId, viewModel = viewModel, canvasState = canvasState,
			previewModel = previewModel, editor = editor, viewOptions = viewOptions, aids = aids,
			colors = colors, typography = typography, camera = camera, viewSize = viewSize,
			sized = sized, canvasOrigin = canvasOrigin, canvasOriginState = canvasOriginState,
			previewGpu = previewGpu, editComposited = editComposited, gpuKey = gpuKey,
			renderKey = renderKey, cameraLiveVersion = cameraLiveVersion,
			overlayLiveVersion = overlayLiveVersion, observeLiveFallback = observeLiveFallback,
			viewportFor = viewportFor, currentViewportFor = currentViewportFor,
			syncEditorViewport = ::syncEditorViewport, focusRequester = focusRequester,
			timelineSkeleton = timelineSkeleton, snapshotGeometry = snapshotGeometry,
			showEditMesh = showEditMesh, showRotation = showRotation, inEditMode = inEditMode,
			showContextMenu = showContextMenu, setShowContextMenu = { showContextMenu = it },
			contextMenuOffset = contextMenuOffset, pieMenuController = pieMenuController,
			pieSlicesFor = ::pieSlicesFor, clearPieTriggerKey = { pieTriggerKey = null },
			referencesShown = referencesShown, shownReferences = ::shownReferences,
			referenceImage = ::referenceImage, selectedReferenceId = selectedReferenceId,
			referenceInteraction = referenceInteraction, referenceHandles = referenceHandles, shownGuides = shownGuides,
			guideDrag = guideDrag, guideLabelMeasurer = guideLabelMeasurer,
			rulerLabelCache = rulerLabelCache, hitShown = hitShown, hitAlpha = hitAlpha,
			frameFlow = frameFlow, informationPose = { informationPose(it) },
			previewHoleActive = previewHoleActive, previewFrameRate = previewFrameRate,
			previewBackend = previewBackend, previewAdvanced = previewAdvanced,
			interactiveActive = interactiveActive, interactiveHoverScreen = interactiveHoverScreen,
			interactiveBrushAdjustAnchor = interactiveBrushAdjustAnchor,
		)
	}
	}
    }
}
