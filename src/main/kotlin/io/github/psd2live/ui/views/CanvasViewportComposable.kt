package io.github.psd2live.ui.views

import kotlinx.coroutines.launch
import io.github.psd2live.ui.SELECTION_TOOLS
import io.github.psd2live.ui.build
import io.github.psd2live.ui.buildPlan
import io.github.psd2live.ui.DirectSourceRenderBinding
import io.github.psd2live.ui.toDirectSourceRenderBinding
import io.github.psd2live.ui.toRenderSnapshot

import io.github.psd2live.core.RigInformationOverlay

import io.github.psd2live.ui.PanShift
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import io.github.psd2live.render.ArtworkDrawList
import io.github.psd2live.render.ArtworkPlan
import io.github.psd2live.render.ArtworkOptions
import io.github.psd2live.render.CanvasGpu
import io.github.psd2live.render.GpuFrame
import io.github.psd2live.render.SkiaGpu
import io.github.psd2live.render.CanvasScene
import io.github.psd2live.render.MeshWireframe
import io.github.psd2live.render.OverlayItem
import io.github.psd2live.render.OverlayScene
import androidx.compose.ui.graphics.nativeCanvas
import io.github.psd2live.render.RigGuides
import io.github.psd2live.render.WireItem
import io.github.psd2live.ui.state.AppSettings
import androidx.compose.ui.graphics.asComposeImageBitmap
import io.github.psd2live.ui.utils.toImageBitmapFast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.CanvasPieMenuKind
import io.github.psd2live.ui.components.CanvasPieMenuOverlay
import io.github.psd2live.ui.components.PieMenuController
import io.github.psd2live.ui.components.PieMenuSlice
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.*
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.CanvasFocusLevel
import io.github.psd2live.ui.drawTransformBox
import io.github.psd2live.ui.CanvasTool
import io.github.psd2live.ui.CreatePlacementKind
import io.github.psd2live.ui.EditHierarchyMode
import io.github.psd2live.ui.MeshPointMode
import io.github.psd2live.ui.commitSplitSession
import io.github.psd2live.ui.PaintShape
import io.github.psd2live.ui.SelectionStyle
import io.github.psd2live.ui.VERTEX_TOOLS
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isAltPressed
import io.github.psd2live.ui.state.isPrimaryPressed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import io.github.psd2live.ui.theme.frostedGlass
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.document.Bounds
import io.github.psd2live.core.RigPreviewModel
import io.github.psd2live.i18n.tr
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.document.CubismViewport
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
import androidx.compose.ui.graphics.asComposeCanvas
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import io.github.psd2live.ui.state.frameIntervalNanos
import io.github.psd2live.ui.state.CanvasBackgroundKind
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PRIMARY_CANVAS_ID
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.ShortcutScope
import io.github.psd2live.ui.tooloptions.OptionRole
import io.github.psd2live.ui.tooloptions.pickVariant
import io.github.psd2live.ui.tooloptions.stepOption
import io.github.psd2live.ui.state.MouseInput
import io.github.psd2live.ui.state.buttonBindingOf
import io.github.psd2live.ui.state.wheelBindingOf
import io.github.psd2live.ui.state.CanvasFocusMode
import io.github.psd2live.ui.state.MeshWireframeScope
import io.github.psd2live.ui.state.TabViewOptions
import io.github.psd2live.ui.state.TabCamera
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
import io.github.psd2live.rig.model.RigDeformedGeometry
import java.awt.BasicStroke
import java.awt.Cursor
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

/** How long a paused preview keeps rendering after a pointer change, so the eased follow settles. */
private const val PAUSED_TRACKING_SETTLE_NANOS = 750_000_000L
/** A restarted paused-physics pump renders at least this long before it may sleep on a settled model. */
private const val PAUSED_PHYSICS_WARMUP_NANOS = 400_000_000L
/** How often a paused-physics pump at rest looks for a new pose or a swing. */
private const val PAUSED_PHYSICS_POLL_MILLIS = 16L

/** Pointer travel, in dp, that a zoom drag counts as one wheel notch. */
private const val ZOOM_DRAG_NOTCH_PX = 24f

/** The tools whose tip has an angle a wheel notch can turn. */
private val ANGLED_BRUSH_TOOLS = setOf(CanvasTool.BRUSH, CanvasTool.SMOOTH, CanvasTool.INFLATE, CanvasTool.WEIGHT_PAINT)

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
    DisposableEffect(viewModel, renderKey) {
        onDispose {
            viewModel.releaseRetainedCanvasFrame(renderKey)
            // Interaction state of the mode being left; the viewport itself stays.
            showContextMenu = false
            camera.brushAdjustButton = null
            camera.temporarySelectButton = null
            camera.endDrag(previewGpu, mode == CanvasMode.PREVIEW && previewHole.get())
            if (mode == CanvasMode.EDIT) {
                editor.endTemporarySelection()
                temporarySelectKey = null
                editor.clearSpringLatch()
                springLoadedKey = null
                springLoadedAction = null
                pieMenuController.dismiss()
                pieTriggerKey = null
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
            editor.endTemporarySelection()
            temporarySelectKey = null
            editor.clearSpringLatch()
            springLoadedKey = null
            springLoadedAction = null
            pieMenuController.dismiss()
            pieTriggerKey = null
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
		?.takeIf { id -> previewModel?.rig?.puppet?.parameters?.any { it.id == id } == true } else null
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
		!onionOn || previewModel == null -> emptyList()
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
			return Offset(viewport.canvasX(local.x).toFloat(), viewport.canvasY(local.y).toFloat())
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
	val pausedPoseKey = if (continuousPump) Unit else if (layoutMotionPose) canvasState.previewParameterValues else canvasState.parameterValues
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
					while (isActive) {
						// p2lrt's advanced mode simulates on its own clock: it never reports rest, so it keeps rendering.
						while (isActive && !runtimeSimulates && !viewModel.parameterScrubActive && System.nanoTime() - started > PAUSED_PHYSICS_WARMUP_NANOS && viewModel.previewSettled &&
							System.nanoTime() - lastPointerActivityNanos.get() > PAUSED_TRACKING_SETTLE_NANOS) {
							val pose = viewModel.state.value.previewPanelState().parameterValues
							if (pose != lastPose) { lastPose = pose; break }
							if (camera.version != lastCameraVersion) { lastCameraVersion = camera.version; break }
							if (viewModel.parameterScrubVersion != lastScrubVersion) { lastScrubVersion = viewModel.parameterScrubVersion; break }
							delay(PAUSED_PHYSICS_POLL_MILLIS)
						}
						lastCameraVersion = camera.version
						lastScrubVersion = viewModel.parameterScrubVersion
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

	fun runCanvasCommand(action: ShortcutAction, shift: Boolean, wheel: Boolean): Boolean {
		if (action == ShortcutAction.QUICK_PREVIEW) {
			if (previewModel != null && !canvasState.workspaceEditBusy) {
				notePendingCamera()
				persistCamera()
				editor.toggleQuickPreview()
			}
			return true
		}
		// Camera commands sit outside the mode and busy gates, as they always have: a
		// long commit must not take the view controls away.
		when (action) {
			ShortcutAction.FRAME_VIEW -> {
				if (mode == CanvasMode.EDIT) frameSelection() else resetCamera()
				return true
			}
			ShortcutAction.RESET_CAMERA -> {
				resetCamera()
				return true
			}
			else -> Unit
		}
		// The canvas aids are view options and a pose: like the camera, a running commit does not hold them up.
		when (action) {
			ShortcutAction.TOGGLE_GRID, ShortcutAction.TOGGLE_GUIDES, ShortcutAction.LOCK_GUIDES,
			ShortcutAction.TOGGLE_SNAP, ShortcutAction.TOGGLE_ONION_SKIN -> {
				if (mode != CanvasMode.EDIT || previewModel == null) return false
				val a = viewOptions.aids
				val next = when (action) {
					ShortcutAction.TOGGLE_GRID -> a.copy(showGrid = !a.showGrid)
					ShortcutAction.TOGGLE_GUIDES -> a.copy(showGuides = !a.showGuides)
					ShortcutAction.LOCK_GUIDES -> a.copy(guidesLocked = !a.guidesLocked)
					ShortcutAction.TOGGLE_SNAP -> a.copy(snap = !a.snap)
					else -> a.copy(onionSkin = !a.onionSkin)
				}
				viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(aids = next), mode)
				return true
			}
			ShortcutAction.FOCUS_MODE_CYCLE -> {
				if (mode != CanvasMode.EDIT || previewModel == null) return false
				viewModel.setCanvasViewOptions(canvasId, viewOptions.cycleFocusMode(), mode)
				return true
			}
			ShortcutAction.RANDOM_POSE -> {
				if (previewModel == null) return false
				viewModel.applyRandomPose(canvasId)
				return true
			}
			ShortcutAction.RESTORE_RANDOM_POSE -> {
				viewModel.restoreRandomPose()
				return true
			}
			else -> Unit
		}
		if (action == ShortcutAction.TOGGLE_OBJECT_MODE) {
			if (previewModel == null) return false
			if (!editor.busy && !canvasState.workspaceEditBusy) {
				editor.toggleFocusLevel()
			}
			return true
		}
		CanvasModeChoice.entries.firstOrNull { it.shortcut == action }?.let { choice ->
			if (previewModel == null) return false
			if (!editor.busy && !canvasState.workspaceEditBusy) editor.chooseCanvasMode(choice)
			return true
		}
		if (mode != CanvasMode.EDIT || previewModel == null) return false
		// Consumes rather than falls through while a commit is running.
		if (editor.busy || canvasState.workspaceEditBusy) return true
		return when (action) {
			ShortcutAction.SELECT_ALL -> { editor.selectAll(); true }
			ShortcutAction.INVERT_SELECTION -> { editor.selectAll(true); true }
			ShortcutAction.TOOL_SELECT -> { editor.activateTool(CanvasTool.SELECT); true }
			// Transform is merged into the unified Arrow (SELECT) tool in Rig/Mesh modes; Paint keeps PAINT_TRANSFORM.
			ShortcutAction.TOOL_TRANSFORM -> {
				editor.activateTool(if (editor.hierarchyMode == EditHierarchyMode.PAINT) CanvasTool.PAINT_TRANSFORM else CanvasTool.SELECT); true
			}
			ShortcutAction.TOOL_LASSO_SELECT -> { editor.activateTool(CanvasTool.LASSO_SELECT); true }
			ShortcutAction.TOOL_BRUSH_SELECT -> { editor.activateTool(CanvasTool.BRUSH_SELECT); true }
			ShortcutAction.TOOL_BRUSH -> { editor.activateTool(CanvasTool.BRUSH); true }
			ShortcutAction.TOOL_SMOOTH -> { editor.activateTool(CanvasTool.SMOOTH); true }
			ShortcutAction.TOOL_INFLATE -> { editor.activateTool(CanvasTool.INFLATE); true }
			ShortcutAction.TOOL_SKELETON_POSE -> { editor.activateTool(CanvasTool.SKELETON_POSE); true }
			ShortcutAction.TOOL_SKELETON_EDIT -> { editor.activateTool(CanvasTool.SKELETON_EDIT); true }
			ShortcutAction.TOOL_CREATE_WARP -> { editor.activateTool(CanvasTool.CREATE_WARP); true }
			ShortcutAction.TOOL_CREATE_ROTATION -> { editor.activateTool(CanvasTool.CREATE_ROTATION); true }
			ShortcutAction.TOOL_CREATE_DEFORM_PATH -> { editor.activateTool(CanvasTool.CREATE_DEFORM_PATH); true }
			ShortcutAction.TOOL_GLUE -> { editor.activateTool(CanvasTool.GLUE); true }
			ShortcutAction.TOOL_SUBDIVIDE -> { editor.activateTool(CanvasTool.SUBDIVIDE); true }
			ShortcutAction.TOOL_KNIFE -> { editor.activateTool(CanvasTool.MESH_KNIFE); true }
			ShortcutAction.TOOL_MESH_POINT -> { editor.activateTool(CanvasTool.MESH_POINT); true }
			ShortcutAction.TOOL_MESH_DELETE -> { editor.activateTool(CanvasTool.MESH_DELETE); true }
			ShortcutAction.MESH_RECONNECT -> {
				if (editor.hierarchyMode == EditHierarchyMode.EDIT && editor.editable) {
					editor.reconnectMesh()
					true
				} else false
			}
			ShortcutAction.TOOL_ARTMESH_SPLIT -> { editor.activateTool(CanvasTool.ARTMESH_SPLIT); true }
			ShortcutAction.TOOL_WEIGHT_PAINT -> { editor.activateTool(CanvasTool.WEIGHT_PAINT); true }
			ShortcutAction.TOOL_WEIGHT_GRADIENT -> { editor.activateTool(CanvasTool.WEIGHT_GRADIENT); true }
			ShortcutAction.TOOL_SIM_OBSTACLE -> { editor.activateTool(CanvasTool.SIM_OBSTACLE); true }
			ShortcutAction.TOOL_SIM_COLLISION_PAINT -> { editor.activateTool(CanvasTool.SIM_COLLISION_PAINT); true }
			ShortcutAction.TOOL_SIM_TEXTURE_DIRECTION -> { editor.activateTool(CanvasTool.SIM_TEXTURE_DIRECTION); true }
			ShortcutAction.TOOL_INTERIOR -> { editor.activateTool(CanvasTool.INTERIOR); true }
			ShortcutAction.TOOL_FEATURE -> { editor.activateTool(CanvasTool.FEATURE); true }
			ShortcutAction.SELECTION_STYLE_BOX -> { editor.selectionStyle = SelectionStyle.BOX; true }
			ShortcutAction.SELECTION_STYLE_LASSO -> { editor.selectionStyle = SelectionStyle.LASSO; true }
			ShortcutAction.SELECT_LINKED -> { editor.selectLinked(); true }
			ShortcutAction.MIRROR_KEYFORM -> editor.editable && editor.keyformMirrorPlan(CanvasEditor.KeyformMirrorAction.TO_OPPOSITE_KEY) != null &&
				true.also { editor.mirrorKeyform(CanvasEditor.KeyformMirrorAction.TO_OPPOSITE_KEY) }
			ShortcutAction.SOFT_SELECTION_TOGGLE -> (editor.hierarchyMode == EditHierarchyMode.DEFORM) && true.also { editor.softSelection = !editor.softSelection }
			ShortcutAction.TEMPORARY_DEFORM -> when {
				!editor.showTransformControls && editor.canBeginTemporaryWarp() -> {
					editor.showTransformControls = true
					true
				}
				editor.canBeginTemporaryWarp() -> {
					editor.changeTransformCageDivisions(if (editor.transformCageDivisions == 1) 2 else 1)
					true
				}
				else -> false
			}
			ShortcutAction.KEYFORM_COPY -> editor.canCopyKeyform() && true.also { editor.copyKeyform() }
			ShortcutAction.KEYFORM_PASTE -> editor.keyformToolCommands(CanvasEditor.KeyformToolAction.PASTE).isNotEmpty() &&
				true.also { editor.runKeyformTool(CanvasEditor.KeyformToolAction.PASTE) }
			ShortcutAction.KEYFORM_RESET -> editor.keyformToolCommands(CanvasEditor.KeyformToolAction.RESET_DEFAULT).isNotEmpty() &&
				true.also { editor.runKeyformTool(CanvasEditor.KeyformToolAction.RESET_DEFAULT) }
			// The first axis the key sits between keys of; the menu lists each.
			ShortcutAction.KEYFORM_INTERPOLATE -> editor.keyformInterpolationAxes().firstOrNull()?.let { parameter ->
				editor.runKeyformTool(CanvasEditor.KeyformToolAction.INTERPOLATE, parameter); true } ?: false
			ShortcutAction.LAYER_TO_FRONT -> viewModel.reorderSelectedLayers("front")
			ShortcutAction.LAYER_FORWARD -> viewModel.reorderSelectedLayers("forward")
			ShortcutAction.LAYER_BACKWARD -> viewModel.reorderSelectedLayers("backward")
			ShortcutAction.LAYER_TO_BACK -> viewModel.reorderSelectedLayers("back")
			ShortcutAction.LAYER_TOGGLE_REFERENCE -> viewModel.toggleSelectedLayersReference()
			ShortcutAction.REFERENCE_TOGGLE_SHOWN -> { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showReference = !viewOptions.showReference), mode); true }
			ShortcutAction.PICK_OPTION_1, ShortcutAction.PICK_OPTION_2, ShortcutAction.PICK_OPTION_3,
			ShortcutAction.PICK_OPTION_4, ShortcutAction.PICK_OPTION_5 -> editor.pickVariant(action.pickIndex!!)
			ShortcutAction.CANCEL -> {
				if (pieMenuController.active != null) {
					pieMenuController.dismiss()
					pieTriggerKey = null
					true
				} else if (showContextMenu) {
					showContextMenu = false
					true
				} else if (referenceInteraction.active) {
					referenceInteraction.cancel()
					true
				} else if (selectedReference() != null) {
					viewModel.selectReference(null, canvasId, canvasState.activeWorkspace.id)
					true
				} else {
					editor.handleEscape()
					true
				}
			}
			ShortcutAction.FINISH_PATH -> {
				when {
					editor.hasActiveInflatePin -> { editor.confirmInflatePin(); true }
					viewModel.swingSession != null -> { viewModel.commitSwing(); true }
					editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintTransform != null -> { editor.applyPaintTransform(); true }
					editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintSelectDraft.isNotEmpty() -> editor.finishPaintPolygon()
					editor.tool == CanvasTool.ARTMESH_SPLIT && editor.splitSession != null -> {
						val s = editor.splitSession!!
						if (s.drawingCurve) s.finishCurrentCurve()
						else if (s.regions.size >= 2) editor.commitSplitSession()
						true
					}
					editor.knifing -> { editor.finishKnife(); true }
					editor.tool == CanvasTool.INTERIOR -> editor.interiorTool.finish()
					editor.placement != null && editor.placement?.kind != CreatePlacementKind.PATH -> {
						editor.confirmPlacement(); true
					}
					editor.tool == CanvasTool.CREATE_DEFORM_PATH || editor.drawingPath ||
						editor.placement?.kind == CreatePlacementKind.PATH -> {
						editor.finishPath(); true
					}
					editor.placement != null -> { editor.confirmPlacement(); true }
					editor.tool == CanvasTool.GLUE -> { editor.applyGlue(); true }
					else -> false
				}
			}
			// Rig mode copies, cuts and pastes objects; the other modes leave the chords to what they hold.
			ShortcutAction.COPY -> editor.isRigMode && viewModel.copyObjects()
			ShortcutAction.CUT -> editor.isRigMode && editor.editable && viewModel.cutObjects()
			ShortcutAction.PASTE -> editor.isRigMode && editor.editable && viewModel.pasteObjects()
			ShortcutAction.DELETE_SELECTION -> {
				if (selectedReference() != null) { referenceInteraction.cancel(); viewModel.removeReference(requireNotNull(selectedReference()).id); true }
				else if (editor.tool == CanvasTool.ARTMESH_SPLIT && editor.splitSession != null) { editor.splitSession?.deleteSelectedCurve(); true }
				else if (editor.knifing || editor.drawingPath) { editor.undoDraftPoint(); true }
				else if (editor.tool == CanvasTool.INTERIOR) { editor.interiorTool.deleteSelection(); true }
				else if (editor.tool == CanvasTool.SIM_OBSTACLE) { editor.simObstacleTool.deleteSelection(); true }
				else if (editor.tool == CanvasTool.CREATE_DEFORM_PATH || editor.activePath != null) { editor.deletePathPoint(); true }
				else if (editor.hierarchyMode == EditHierarchyMode.EDIT) { editor.deleteMeshSelection(); true }
				else if (editor.hierarchyMode == EditHierarchyMode.PAINT) { editor.deleteInPaint(); true }
				else if (editor.isRigMode && editor.editable) { viewModel.deleteSelectedObjects() }
				else false
			}
			ShortcutAction.TOOL_PAINT_BRUSH -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.activateTool(CanvasTool.PAINT_BRUSH); true
			}
			ShortcutAction.TOOL_PAINT_PENCIL -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.activateTool(CanvasTool.PAINT_PENCIL); true
			}
			ShortcutAction.TOOL_PAINT_ERASER -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.activateTool(CanvasTool.PAINT_ERASER); true
			}
			ShortcutAction.TOOL_PAINT_BUCKET -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.activateTool(CanvasTool.PAINT_BUCKET); true
			}
			ShortcutAction.TOOL_PAINT_EYEDROPPER -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.activateTool(CanvasTool.PAINT_EYEDROPPER); true
			}
			// The shape chords pick a shape, and with it the shape tool: the three are one tool
			// with three faces, so a chord is enough to start drawing with the face it names.
			ShortcutAction.TOOL_PAINT_LINE -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.selectPaintShape(PaintShape.LINE); true
			}
			ShortcutAction.TOOL_PAINT_RECT -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.selectPaintShape(PaintShape.RECTANGLE); true
			}
			ShortcutAction.TOOL_PAINT_ELLIPSE -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.selectPaintShape(PaintShape.ELLIPSE); true
			}
			ShortcutAction.TOOL_PAINT_SELECT, ShortcutAction.TOOL_PAINT_GRADIENT, ShortcutAction.TOOL_PAINT_BLUR,
			ShortcutAction.TOOL_PAINT_TRANSFORM -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.paintShortcut(action)
			}
			ShortcutAction.PAINT_DESELECT, ShortcutAction.PAINT_FILL_SELECTION, ShortcutAction.PAINT_RESET_COLORS,
			ShortcutAction.PAINT_LOCK_ALPHA -> editor.hierarchyMode == EditHierarchyMode.PAINT && editor.paintShortcut(action)
			ShortcutAction.PAINT_SHAPE_CYCLE -> {
				if (editor.hierarchyMode != EditHierarchyMode.PAINT) editor.setHierarchyMode(EditHierarchyMode.PAINT)
				editor.cyclePaintShape(); true
			}
			// The brush keys drive whichever brush is in hand - the deform, weight or skeleton weight brush, the paint
			// tip, the shape's line, or Preview Interactive's grab brush - through one unified standard.
			ShortcutAction.BRUSH_RADIUS_DOWN -> if (interactiveActive) {
				val cur = viewModel.previewInteractiveGrabRadius
				val next = if (cur <= 12f) 0f else (cur / 1.2f).roundToInt().toFloat().coerceAtLeast(0f)
				viewModel.previewInteractiveGrabRadius = if (next < 8f) 0f else next
				true
			} else editor.stepOption(OptionRole.SIZE, up = false)
			ShortcutAction.BRUSH_RADIUS_UP -> if (interactiveActive) {
				val cur = viewModel.previewInteractiveGrabRadius
				val next = if (cur <= 1f) 16f else (cur * 1.2f).roundToInt().toFloat().coerceAtMost(240f)
				viewModel.previewInteractiveGrabRadius = next
				true
			} else editor.stepOption(OptionRole.SIZE, up = true)
			ShortcutAction.BRUSH_HARDNESS_DOWN -> editor.stepOption(OptionRole.HARDNESS, up = false)
			ShortcutAction.BRUSH_HARDNESS_UP -> editor.stepOption(OptionRole.HARDNESS, up = true)
			ShortcutAction.PAINT_OPACITY_DOWN -> editor.stepOption(OptionRole.OPACITY, up = false)
			ShortcutAction.PAINT_OPACITY_UP -> editor.stepOption(OptionRole.OPACITY, up = true)
			// A wheel notch only turns a deform brush's tip; with any other tool the wheel keeps zooming.
			ShortcutAction.BRUSH_ROTATE_LEFT -> if (wheel && editor.tool !in ANGLED_BRUSH_TOOLS) false else {
				val step = if (shift) 45f else 15f
				editor.brushAngle = (editor.brushAngle - step).mod(360f)
				true
			}
			ShortcutAction.BRUSH_ROTATE_RIGHT -> if (wheel && editor.tool !in ANGLED_BRUSH_TOOLS) false else {
				val step = if (shift) 45f else 15f
				editor.brushAngle = (editor.brushAngle + step).mod(360f)
				true
			}
			ShortcutAction.BRUSH_SHAPE_CYCLE -> {
				editor.cycleBrushShape()
				true
			}
			ShortcutAction.AXIS_CONSTRAIN_X -> {
				// Painting has no axis to constrain, so in paint mode X is what it is in every
				// paint program: the foreground and background colours change places.
				if (editor.hierarchyMode == EditHierarchyMode.PAINT) {
					editor.swapPaintColors(); true
				} else {
					editor.axis = if (editor.axis == "x") null else "x"; true
				}
			}
			ShortcutAction.AXIS_CONSTRAIN_Y -> { editor.axis = if (editor.axis == "y") null else "y"; true }
			else -> false
		}
	}

	fun pieSlicesFor(kind: CanvasPieMenuKind): List<PieMenuSlice> = when (kind) {
		CanvasPieMenuKind.MODE_FOCUS -> {
			val canElementFocus = editor.inElementFocus || editor.target()?.kind in setOf("mesh", "warp")
			listOf(
				PieMenuSlice(
					id = "mode.deform",
					label = tr("pie.mode.deform"),
					active = editor.inObjectFocus,
					onSelect = {
						if (!editor.isRigMode) editor.setHierarchyMode(EditHierarchyMode.DEFORM)
						editor.exitElementFocus()
					},
				),
				PieMenuSlice(
					id = "mode.elementFocus",
					label = tr("pie.mode.elementFocus"),
					active = editor.inElementFocus,
					enabled = canElementFocus,
					onSelect = {
						if (!editor.isRigMode) editor.setHierarchyMode(EditHierarchyMode.DEFORM)
						editor.enterElementFocus()
					},
				),
				PieMenuSlice(
					id = "mode.mesh",
					label = tr("pie.mode.mesh"),
					active = editor.hierarchyMode == EditHierarchyMode.EDIT,
					onSelect = { editor.setHierarchyMode(EditHierarchyMode.EDIT) },
				),
				PieMenuSlice(
					id = "mode.simulate",
					label = tr("pie.mode.simulate"),
					active = editor.hierarchyMode == EditHierarchyMode.SIMULATE,
					onSelect = { editor.setHierarchyMode(EditHierarchyMode.SIMULATE) },
				),
				PieMenuSlice(
					id = "mode.skeleton",
					label = tr("pie.mode.skeleton"),
					active = editor.hierarchyMode == EditHierarchyMode.SKELETON,
					onSelect = { editor.setHierarchyMode(EditHierarchyMode.SKELETON) },
				),
				PieMenuSlice(
					id = "mode.paint",
					label = tr("pie.mode.paint"),
					active = editor.hierarchyMode == EditHierarchyMode.PAINT,
					onSelect = { editor.setHierarchyMode(EditHierarchyMode.PAINT) },
				),
			)
		}
		CanvasPieMenuKind.VIEW_OVERLAY -> {
			val deformersOn = viewOptions.showWarp || viewOptions.showRotation
			listOf(
				PieMenuSlice(
					id = "view.mesh",
					label = tr("pie.view.mesh"),
					active = showMesh,
					onSelect = {
						val updated = if (mode == CanvasMode.EDIT) {
							viewOptions.withShowMeshForMode(inEditMode, !showMesh)
						} else {
							viewOptions.copy(showMesh = !viewOptions.showMesh)
						}
						viewModel.setCanvasViewOptions(canvasId, updated, mode)
					},
				),
				PieMenuSlice(
					id = "view.deformers",
					label = tr("pie.view.deformers"),
					active = deformersOn,
					onSelect = {
						val next = !deformersOn
						viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showWarp = next, showRotation = next), mode)
					},
				),
				PieMenuSlice(
					id = "view.skeleton",
					label = tr("pie.view.skeleton"),
					active = viewOptions.showSkeleton,
					onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showSkeleton = !viewOptions.showSkeleton), mode) },
				),
				PieMenuSlice(
					id = "view.reference",
					label = tr("pie.view.reference"),
					active = viewOptions.showReference,
					onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.copy(showReference = !viewOptions.showReference), mode) },
				),
				PieMenuSlice(
					id = "view.focus",
					label = tr("pie.view.focus"),
					active = viewOptions.effectiveFocusMode != CanvasFocusMode.NORMAL,
					onSelect = { viewModel.setCanvasViewOptions(canvasId, viewOptions.cycleFocusMode(), mode) },
				),
				PieMenuSlice(
					id = "view.resetView",
					label = tr("pie.view.resetView"),
					active = false,
					onSelect = { resetCamera() },
				),
			)
		}
	}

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
                    editor.endTemporarySelection()
                    temporarySelectKey = null
                    editor.clearSpringLatch()
                    springLoadedKey = null
                    springLoadedAction = null
                    pieMenuController.dismiss()
                    pieTriggerKey = null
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
				val modeScope = when (editor.hierarchyMode) {
					EditHierarchyMode.SIMULATE -> ShortcutScope.CANVAS_SIMULATE
					EditHierarchyMode.SKELETON -> ShortcutScope.CANVAS_SKELETON
					EditHierarchyMode.PAINT -> ShortcutScope.CANVAS_PAINT
					else -> ShortcutScope.CANVAS_RIG_MESH
				}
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
                val mouseScope = when (editor.hierarchyMode) {
                    EditHierarchyMode.SIMULATE -> ShortcutScope.CANVAS_SIMULATE
                    EditHierarchyMode.SKELETON -> ShortcutScope.CANVAS_SKELETON
                    EditHierarchyMode.PAINT -> ShortcutScope.CANVAS_PAINT
                    else -> ShortcutScope.CANVAS_RIG_MESH
                }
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
                    hitShown = viewModel.previewHitTest(previewModel, geometry, viewport.canvasX(change.position.x).toFloat(),
                        -viewport.canvasY(change.position.y).toFloat())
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
				if (!camera.isDragging && mode == CanvasMode.PREVIEW && canvasState.mouseTrackingEnabled) {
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
				val wheelScope = when (editor.hierarchyMode) {
					EditHierarchyMode.SIMULATE -> ShortcutScope.CANVAS_SIMULATE
					EditHierarchyMode.SKELETON -> ShortcutScope.CANVAS_SKELETON
					EditHierarchyMode.PAINT -> ShortcutScope.CANVAS_PAINT
					else -> ShortcutScope.CANVAS_RIG_MESH
				}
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
		val liveModelMemo = remember { LiveModelMemo() }
		val descendantLayersMemo = remember { DescendantLayersMemo() }
		val selectionBoundsMemo = remember { SelectionBoundsMemo() }
		val warpPointsMemo = remember { WarpPointsMemo() }
		val renderSnapshotMemo = remember { RenderSnapshotMemo() }
		val artworkDrawListMemo = remember { ArtworkDrawListMemo() }
		val meshWireframeMemo = remember { MeshWireframeMemo() }
		val rigGuidesMemo = remember { RigGuidesMemo() }
		val rulerLabelCache = remember { RulerLabelCache() }
		// The edit canvas is drawn by the window compositor under its picture when it composites: a pose, a hover or
		// a dragged point then records this canvas and its overlay again, not the whole window.
		if (mode == CanvasMode.EDIT && previewModel != null) {
			CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/reference-background", editComposited, canvasOriginState,
				order = -2, layer = null, liveVersion = if (referencesShown) cameraLiveVersion else null) {
				if (!editComposited) observeLiveFallback()
				when (background.kind) {
					// One cached texture fill replaces thousands of per-frame checkerboard draw calls.
					CanvasBackgroundKind.CHECKER -> drawRect(brush = checkerboardBrush)
					CanvasBackgroundKind.SOLID -> drawRect(color = solidBackground)
					// Src overwrites the chrome already painted underneath, so the transparent window shows
					// the desktop here. Not quite zero alpha: Windows passes clicks on fully clear pixels
					// through to whatever is behind the window, which would take pan and zoom with them.
					CanvasBackgroundKind.TRANSPARENT -> drawRect(color = TransparentCanvasFill, blendMode = BlendMode.Src)
				}
				if (referencesShown) {
					val viewport = currentViewportFor(viewSize)
					for ((reference, raster) in shownReferences()) if (reference.under) drawReference(reference, referenceImage(raster), viewport)
				}
			}
		}
		CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/art", editComposited, canvasOriginState,
			order = -1, clear = mode != CanvasMode.EDIT || previewModel == null, layer = null,
			liveVersion = if (mode == CanvasMode.EDIT) artLiveVersion else null) {
			// Same placement read as the mesh overlay, so both pictures invalidate together.
			canvasOrigin.x
			val w = size.width.toInt().coerceAtLeast(1)
			val h = size.height.toInt().coerceAtLeast(1)

			val baseModel = previewModel
			if (baseModel == null) {
				// The welcome surface is an application page, not a transparent artwork canvas.
				drawRect(color = colors.windowBackground)
				return@CompositedCanvas
			}
			// Non-composited Edit fallback: flush coalesced pointer drag/hover and subscribe BEFORE reading displayPuppet.
			if (mode == CanvasMode.EDIT && !editComposited) observeLiveFallback()
			val livePuppet = if (mode == CanvasMode.EDIT) editor.displayPuppet else null
			val model = if (livePuppet != null && livePuppet !== baseModel.rig.puppet) {
				liveModelMemo.model(baseModel, livePuppet)
			} else {
				baseModel
			}

			val informationNames = viewOptions.warpShowNames
			val informationIndices = viewOptions.warpShowIndices
			val informationSelectedOnly = filterSelectedOnly
			val selectedLayerId = if (allowSelectionChrome) canvasState.selectedLayerId else null
			val selectedDeformerId = if (allowSelectionChrome) canvasState.selectedDeformerId else null
			val effectiveSelectedLayerIds = effectiveSelectedLayerIds(
				allowSelectionChrome = allowSelectionChrome,
				mode = mode,
				editorObjectMode = editor.objectMode,
				editorObjects = editor.objects,
				selectedLayerId = selectedLayerId,
				selectedLayerIds = canvasState.selectedLayerIds,
			)
			val hasActiveSelection = effectiveSelectedLayerIds.isNotEmpty() || selectedDeformerId != null
			val isDimmingActive = dimUnselected && hasActiveSelection

			// Hover annotation: a wash over the artwork in the component's own colour, not a box around
			// it. A deformer owns no texture of its own, so previewing one lights up everything it
			// deforms — which is exactly what the deformer is.
			val hoveredLayerId = if (allowSelectionChrome) (editor.hoveredLayerId ?: viewModel.liveHoveredLayerId() ?: canvasState.hoveredLayerId) else null
			val hoveredDeformerId = if (allowSelectionChrome) (editor.hoveredDeformerId ?: viewModel.liveHoveredDeformerId() ?: canvasState.hoveredDeformerId) else null

			val nativeFrame = frameFlow.value
			// The preview runtimes' GPU work for this frame runs here, in the window's Skia context, so the
			// texture drawn below is the frame just requested.
			previewTick.intValue
			val previewDrawn = if (mode == CanvasMode.PREVIEW) previewGpu?.takeIf { it.valid() }?.let { gpu -> gpu.drain(); gpu.resources.frame(renderKey) } else null
			// Path guides never paint outside the Edit tab (see 3e), so they cannot force the
			// preview off its native SDK frame.
			val canUseNativeSdk = mode == CanvasMode.PREVIEW &&
				canvasState.layerVisibility.isEmpty() && canvasState.deformerVisibility.isEmpty() &&
				previewWarpIds.isEmpty() && previewRotationIds.isEmpty() && !showMesh && !informationSelectedOnly && showTexture &&
				!isDimmingActive &&
				hoveredLayerId == null && hoveredDeformerId == null &&
				(!showSelectionBounds || !hasActiveSelection) &&
				canvasState.drawOrderOverrides.isEmpty() && simulated == null && simulationOverlay == null &&
				nativeFrame != null && previewDrawn != null &&
				previewDrawn.width == w && previewDrawn.height == h

			// A snapshot hover temporarily replaces the current model, including its guides and paint tiles.
			val composited = previewGpu?.takeIf { it.composited.value && it.compositing }
			if (canUseNativeSdk && snapshotGeometry == null && composited != null) {
				// The window draws this view's frames under its picture, each frame, through a hole cut here;
				// background, boundary, and live camera transform are computed dynamically inside paint so
				// pan/zoom never invalidates Compose's cached window picture.
				val wasHole = previewHole.get()
				setPreviewHoleActive(true)
				previewHoleHolder.updateAndShow(
					gpu = composited,
					viewId = renderKey,
					forceShow = !wasHole,
					camera = camera,
					model = model,
					background = background,
					checkerboardBrush = checkerboardBrush,
					solidBackground = solidBackground,
					drawDensity = androidx.compose.ui.unit.Density(density, fontScale),
					drawDirection = layoutDirection,
					holeSize = size,
					presentationOrigin = canvasOrigin,
				)
				drawRect(Color.Transparent, blendMode = BlendMode.Clear)
				return@CompositedCanvas
			}

			// Non-composited fallback (non-hole Preview, snapshot): subscribe to live camera ticks.
			if (mode != CanvasMode.EDIT && !editComposited) observeLiveFallback()

			if (mode != CanvasMode.EDIT) when (background.kind) {
				// One cached texture fill replaces thousands of per-frame checkerboard draw calls.
				CanvasBackgroundKind.CHECKER -> drawRect(brush = checkerboardBrush)
				CanvasBackgroundKind.SOLID -> drawRect(color = solidBackground)
				// Src overwrites the chrome already painted underneath, so the transparent window shows
				// the desktop here. Not quite zero alpha: Windows passes clicks on fully clear pixels
				// through to whatever is behind the window, which would take pan and zoom with them.
				CanvasBackgroundKind.TRANSPARENT -> drawRect(color = TransparentCanvasFill, blendMode = BlendMode.Src)
			}

			val viewport = computeViewport(model, w, h)
			// While the camera pans, cached passes are drawn shifted rather than drawn again every step;
			// the pan's release draws them once more at the final camera.
			val panning = camera.isDragging
			fun panShift(key: List<Any?>): PanShift = PanShift(
				key.map { if (it === viewport) viewport.copy(offsetX = 0.0, offsetY = 0.0) else it },
				viewport.offsetX, viewport.offsetY, panning,
			)

			// 2. Draw physical-pixel-snapped 1px canvas boundary
			drawCrispCanvasBoundary(viewport)

			// 3. Multi-channel Rendering: Texture, Mesh, Warp
			// Reference layers pinned to another keyform stay off the canvas at this pose.
			val pinnedAway = if (mode == CanvasMode.EDIT) canvasState.pinnedAwayReferenceIds else emptySet()
			val shownLayerIds = canvasState.effectiveVisibleLayerIds.let { if (pinnedAway.isEmpty()) it else it - pinnedAway }
			val selectedDeformerDescendants = if (selectedDeformerId != null) {
				descendantLayersMemo.get(model, selectedDeformerId, canvasState.hierarchyParentOverrides)
			} else emptySet()
			val targetVisibleLayerIds: Set<String> = when {
				!informationSelectedOnly -> shownLayerIds
				effectiveSelectedLayerIds.isNotEmpty() -> shownLayerIds.filter { it in effectiveSelectedLayerIds }.toSet()
				selectedDeformerId != null -> shownLayerIds.filter { it in selectedDeformerDescendants }.toSet()
				else -> shownLayerIds
			}

			val highlightedLayerIds: Set<String>? = when {
				effectiveSelectedLayerIds.isNotEmpty() -> effectiveSelectedLayerIds
				selectedDeformerId != null -> selectedDeformerDescendants
				else -> null
			}

			val accentArgb = colors.accent.toArgb()
			val hoverTintLayerIds = when {
				hoveredLayerId != null -> setOf(hoveredLayerId)
				hoveredDeformerId != null -> descendantLayersMemo.get(model, hoveredDeformerId, canvasState.hierarchyParentOverrides)
				else -> null
			}
			val hoverTintColor = if (hoveredLayerId != null || hoveredDeformerId != null) accentArgb else 0

			val warpIds = if (mode == CanvasMode.EDIT) editor.activeWarpIds(canvasState) else previewWarpIds
			val rotationIds = if (mode == CanvasMode.EDIT) editor.activeRotationIds(canvasState) else previewRotationIds
			val informationPose = informationPose(nativeFrame)
			val activeEditPose = if (mode == CanvasMode.EDIT && paintSession == null)
				viewModel.canvasPose(canvasState, viewModel.livePose.value)
			else emptyMap()
			val activeEditGeometry: io.github.psd2live.rig.model.RigDeformedGeometry? = null
			val isTransientEditModel = model !== baseModel
			val activeGuidePose = if (mode == CanvasMode.PREVIEW) informationPose else activeEditPose
			val warpEvalPose = activeGuidePose
			val activeWarpPoints = warpPointsMemo.points(model.rig.puppet, warpEvalPose, warpIds)

			if (canUseNativeSdk && snapshotGeometry == null && previewDrawn != null) {
				setPreviewHoleActive(false)
				previewHoleHolder.hide(previewGpu, renderKey)
				// Drawn in this draw, for this frame's request: the texture already matches the camera.
				drawGpuFrame(previewDrawn, presentationOrigin = canvasOrigin)
			} else if (snapshotGeometry == null) {
				if (previewHole.get()) {
					setPreviewHoleActive(false)
					previewHoleHolder.hide(previewGpu, renderKey)
				}
				// Paint is an isolated document-canvas session: its live tiles belong only on the Edit
				// tab, and only until Apply writes them into RigPreviewModel. The Preview tab always
				// keeps showing the last committed atlas, never an in-progress stroke.
				// Document-space paint tiles only line up with the mesh at rest; driving the other
				// layers with the live pose would leave the stroke floating off the art.
				// One geometry per (model, pose, simulation frame): every redraw (a GPU frame arriving, a hover) must
				// see the same instance, or the passes keyed on it would draw again and again.
				val geometry = drawnGeometry.geometry(model, activeEditGeometry,
					if (mode == CanvasMode.EDIT) activeEditPose else informationPose, simulated, transient = isTransientEditModel)

					val modelRef = IdentityKey(model)
					val puppetRef = IdentityKey(model.rig.puppet)
					val atlasRef = IdentityKey(model.atlas)
					val geometryRef = IdentityKey(geometry)
					val guideContentKey = listOf(
						modelRef, activeEditPose, IdentityKey(activeEditGeometry), informationPose,
						viewOptions, warpIds, rotationIds, IdentityKey(activeWarpPoints), targetVisibleLayerIds,
						selectedLayerId, effectiveSelectedLayerIds, selectedDeformerId,
						hoveredLayerId, hoveredDeformerId, accentArgb,
						canvasState.hierarchyParentOverrides, editor.hierarchyMode, editor.focusLevel, editor.objects,
						editor.glueSwapped, editor.drawsTransformBox,
						canvasState.pathShowWidth, canvasState.pathShowHardness,
					)
					val guideKey = guideContentKey + listOf(viewport, w, h)
					val transformBoxOwnsSelection = mode == CanvasMode.EDIT && editor.drawsTransformBox
					// Selection boxes are the only readers of these bounds; preview frames and unselected edits skip the
					// full vertex scan. Memoized across pan/zoom.
					// In Object Focus, CanvasEditorOverlay draws the crisp smooth hover silhouette directly, so avoid
					// stacking a second GPU hover silhouette on top of it.
					val overlayOwnsHoverSilhouette = mode == CanvasMode.EDIT && editor.inObjectFocus
					val hoveredDrawables: List<io.github.psd2live.rig.model.Drawable> =
						if (allowSelectionChrome && !overlayOwnsHoverSilhouette && hoveredLayerId != null && hoveredLayerId !in effectiveSelectedLayerIds) {
							model.rig.puppet.drawables.filter { d ->
								if (d.mesh == null || d.id !in geometry.worldPositions) return@filter false
								val ownLayerId = model.rig.ownLayerIdByDrawableId[d.id.raw] ?: model.rig.layerIdByDrawableId[d.id.raw]
								val texLayerId = model.rig.layerIdByDrawableId[d.id.raw]
								ownLayerId == hoveredLayerId && (texLayerId == null || texLayerId in targetVisibleLayerIds)
							}
						} else emptyList()
					val hoveredNonWarpDeformerId = hoveredDeformerId?.takeIf { defId ->
						allowSelectionChrome && defId != selectedDeformerId &&
							model.rig.puppet.deformers.firstOrNull { it.id.raw == defId } !is io.github.psd2live.rig.model.Deformer.Warp
					}
					val selectionBounds = showSelectionBounds && !transformBoxOwnsSelection &&
						(effectiveSelectedLayerIds.isNotEmpty() || (mode == CanvasMode.EDIT && selectedDeformerId != null))
					val (drawableBounds, deformerBounds) = if (selectionBounds || hoveredNonWarpDeformerId != null) {
						selectionBoundsMemo.bounds(model, geometry)
					} else {
						emptyMap<String, Bounds>() to emptyMap()
					}
					val deformEditTarget = selectedDeformerId?.takeIf {
						mode == CanvasMode.EDIT && showRotation && (
							editor.hierarchyMode == EditHierarchyMode.DEFORM ||
								editor.hierarchyMode == EditHierarchyMode.EDIT
							)
					}
					val globalRotationIds = when {
						mode != CanvasMode.EDIT -> emptySet()
						deformEditTarget != null -> rotationIds - deformEditTarget
						else -> rotationIds
					}
					// The rig guides the GPU draws itself; their names and indices are Compose text over its frame.
					// 3e's paths. A path belongs to the part it deforms, so it is drawn only while that part (or the part's
					// deformer) is selected -- an edit-time guide, never part of the Preview tab's render. Hovering a
					// part in the tree previews its path, the instant feedback the warp channel gives.
					val pathsShown = mode == CanvasMode.EDIT && showDeformPaths && model.rig.puppet.deformPaths.isNotEmpty()
					val selectedPathIds: Set<String> = if (!pathsShown) emptySet() else {
						model.rig.puppet.deformPaths.filter { path ->
							val layerId = model.rig.ownLayerIdByDrawableId[path.drawableId.raw] ?: path.drawableId.raw
							(selectedLayerId != null && layerId == selectedLayerId) ||
								(selectedDeformerId != null && layerId in selectedDeformerDescendants)
						}.mapTo(HashSet()) { it.id }
					}
					val hoveredPathIds: Set<String> = if (!pathsShown) emptySet() else model.rig.puppet.deformPaths.filter { path ->
						hoveredLayerId != null && (model.rig.ownLayerIdByDrawableId[path.drawableId.raw] ?: path.drawableId.raw) == hoveredLayerId
					}.mapTo(HashSet()) { it.id }
					val pathIds = selectedPathIds + hoveredPathIds
					val gpuWarpGuides = gpuReady
					val gpuRotationGuides = gpuReady
					val gpuBoxGuides = gpuReady
					fun gpuRigGuides(): List<OverlayItem> {
						if (!gpuReady) return emptyList()
						// RigGuides outputs world-space coordinates; using a zero-offset viewport makes the
						// result 100% invariant under pan (only depends on viewport.scale and guide content).
						val rigGuidesKey = listOf(guideContentKey, geometryRef, pathIds, viewport.scale)
						return rigGuidesMemo.items(rigGuidesKey) {
							val scaleViewport = viewport.copy(offsetX = 0.0, offsetY = 0.0)
							val guides = RigGuides(scaleViewport)
							val guidePose = activeGuidePose
							if (gpuRotationGuides && globalRotationIds.isNotEmpty()) {
								guides.rotations(io.github.psd2live.core.RigInformationOverlay.rotationNeedles(model.rig.puppet, guidePose,
									scaleViewport, globalRotationIds, selectedDeformerId, hoveredDeformerId, dimUnselected))
							}
							if (gpuBoxGuides && showSelectionBounds && !transformBoxOwnsSelection) {
								val primaryTone = java.awt.Color(accentArgb, true)
								val secondaryTone = java.awt.Color(colors.accent.copy(alpha = 0.60f).toArgb(), true)
								for (layerId in effectiveSelectedLayerIds) {
									val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key
									val isPrimary = layerId == selectedLayerId || effectiveSelectedLayerIds.size == 1
									val tone = if (isPrimary) primaryTone else secondaryTone
									drawableId?.let(drawableBounds::get)?.let {
										guides.selectionBox(it, tone, stroke = if (isPrimary) 1.5f else 1.25f, cornerBracketLength = if (isPrimary) 8 else 5)
									}
								}
								if (mode == CanvasMode.EDIT) selectedDeformerId?.let { defId ->
									val def = model.rig.puppet.deformers.firstOrNull { it.id.raw == defId }
									if (def !is io.github.psd2live.rig.model.Deformer.Warp) {
										deformerBounds[defId]?.let { guides.selectionBox(it, primaryTone, stroke = 1.5f, cornerBracketLength = 8) }
									}
								}
							}
							if (gpuBoxGuides && hoveredNonWarpDeformerId != null) {
								val hoverTone = java.awt.Color(colors.accent.copy(alpha = 0.68f).toArgb(), true)
								deformerBounds[hoveredNonWarpDeformerId]?.let {
									guides.selectionBox(it, hoverTone, stroke = 1.25f, cornerBracketLength = 5)
								}
							}
							if (gpuWarpGuides && warpIds.isNotEmpty()) {
								guides.warps(io.github.psd2live.core.RigInformationOverlay.warpLayers(model.rig.puppet, activeWarpPoints, warpIds,
									selectedDeformerId, hoveredDeformerId, dimUnselected))
							}
							if (pathIds.isNotEmpty()) {
								guides.paths(io.github.psd2live.core.RigInformationOverlay.deformPathLooks(model.rig.puppet, geometry, scaleViewport,
									pathIds, showWidth = canvasState.pathShowWidth, showHardness = canvasState.pathShowHardness,
									selectedPathIds = selectedPathIds, hoveredPathIds = hoveredPathIds))
							}
							guides.items
						}
					}

					// 3b's choice of meshes. The GPU draws them in its frame; the Java2D guide pass draws them in software.
					// Preview Mesh (read-only wireframe for non-edited / object-level / hovered meshes) ONLY renders
					// when showPreviewMesh is explicitly ON, so editing or hovering other parts never pops up yellow wireframes.
					val allowPreviewWireframe = if (mode == CanvasMode.EDIT) {
						shouldRenderPreviewMeshWireframe(
							editor.hierarchyMode,
							showPreviewMesh,
							viewOptions.meshWireframeScope,
						)
					} else {
						showPreviewMesh
					}
					val wireItems: List<WireItem> = if (!allowPreviewWireframe) emptyList() else buildList {
						fun wire(drawable: io.github.psd2live.rig.model.Drawable, selected: Boolean, dimmed: Boolean, hovered: Boolean = false) {
							if (drawable.mesh == null || drawable.id !in geometry.worldPositions) return
							val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: return
							if (layerId !in targetVisibleLayerIds) return
							add(WireItem(drawable, layerId, selected, dimmed, hovered))
						}
						if (mode == CanvasMode.EDIT) {
							val overlayDrawsMesh = editor.hierarchyMode == EditHierarchyMode.EDIT ||
								((editor.hierarchyMode == EditHierarchyMode.DEFORM || editor.hierarchyMode == EditHierarchyMode.SIMULATE) &&
									editor.target()?.kind == "mesh")
							if (!overlayDrawsMesh && effectiveSelectedLayerIds.isNotEmpty()) {
								for (drawable in model.rig.puppet.drawables) {
									val ownId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: model.rig.layerIdByDrawableId[drawable.id.raw]
									if (ownId in effectiveSelectedLayerIds) wire(drawable, selected = true, dimmed = false)
								}
							}
							if (hoveredLayerId != null && hoveredLayerId !in effectiveSelectedLayerIds) {
								for (drawable in model.rig.puppet.drawables) {
									val ownId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: model.rig.layerIdByDrawableId[drawable.id.raw]
									if (ownId == hoveredLayerId) wire(drawable, selected = false, dimmed = false, hovered = true)
								}
							}
						} else {
							for (drawable in model.rig.puppet.drawables) {
								wire(drawable, selected = false, dimmed = false)
							}
						}
					}

					// 3a''. Reference images and layers under the model: drawn before the artwork, whose frame clears to transparent.
					// Background references are drawn by the separate live pass below the rig.
					val referenceLayersShown = mode == CanvasMode.EDIT && showTexture && model.referenceLayerIds.isNotEmpty()
					if (referenceLayersShown && !viewOptions.referenceLayersOver) drawIntoCanvas { target ->
						ReferenceLayerPainter.paint(target.nativeCanvas, model, geometry, viewport, targetVisibleLayerIds)
					}

					// 3a. Texture Channel. The artwork always renders opaque; legibility of the
					// overlays comes from the focus/dim options instead of a global transparency.
					val paintLayerId = paintSession?.layerId
					val effectiveVisible = if (paintLayerId != null) {
						targetVisibleLayerIds - setOf(paintLayerId)
					} else {
						targetVisibleLayerIds
					}
					if (gpuReady) {
						val options = ArtworkOptions(
							visibleLayerIds = effectiveVisible,
							drawOrderOverrides = canvasState.drawOrderOverrides,
							dimUnselected = dimUnselected,
							highlightedLayerIds = highlightedLayerIds,
							dimmedAlphaMultiplier = dimUnselectedOpacity,
							tintLayerIds = hoverTintLayerIds,
							tintColor = hoverTintColor,
						)
						val wireKey = wireItems.map { listOf(it.drawable.id, it.selected, it.dimmed, it.hovered) }
						val hoverSilhouetteKey = if (hoveredDrawables.isEmpty() || hoverTintColor == 0) null
							else hoveredDrawables.map { it.id } to hoverTintColor
						val gpuPaint = paintSession?.takeIf { showTexture && it.gpuPreview }
						CanvasGpu.draw(awtWindow, gpuKey, listOf(puppetRef, atlasRef, geometryRef, viewport, w, h, options, showTexture, sourcePixels, wireKey,
							hoverSilhouetteKey, guideKey, pathIds, canvasState.pathShowWidth, canvasState.pathShowHardness,
							IdentityKey(gpuPaint), gpuPaint?.gpuVersion)) {
							val paint = gpuPaint?.let { session ->
								val full = paintUploaded[0] !== session
								paintUploaded[0] = session
								io.github.psd2live.render.PaintScene(session, session.docWidth, session.docHeight,
									listOfNotNull(session.takeGpuUpload(full)), session.shownCorners)
							}
							val rigSnapshot = renderSnapshotMemo.snapshot(model, sourcePixels)
							val pageOverride = renderSnapshotMemo.pageOverride(model, sourcePixels)
							val artworkPlan = if (showTexture) artworkDrawListMemo.build(model, geometry, options, pageOverride) else ArtworkPlan.EMPTY
							val hoverSilhouetteItems = if (hoverSilhouetteKey == null) emptyList()
								else MeshWireframe.hoverSilhouette(geometry, hoveredDrawables, hoverTintColor)
							CanvasScene(
								w, h, viewport,
								rigSnapshot,
								geometry,
								artworkPlan.draws,
								OverlayScene(meshWireframeMemo.items(geometry, wireItems, wireKey, showTexture) + hoverSilhouetteItems + gpuRigGuides()),
								paint,
								nodes = artworkPlan.nodes,
							)
						}?.let { drawGpuFrame(it) }
					} else if (showTexture && editingPainter != null) drawIntoCanvas { target ->
						val key = listOf(
							IdentityKey(editingPainter), puppetRef, geometryRef, viewport, w, h,
							effectiveVisible, canvasState.drawOrderOverrides, dimUnselected, dimUnselectedOpacity,
							highlightedLayerIds, hoverTintLayerIds, hoverTintColor, IdentityKey(sourceImages),
						)
						artworkCache.draw(target.skiaCanvas, key, w, h, panShift(key)) { recording ->
							editingPainter.paint(
								recording, model, geometry, viewport, 1.0f,
								visibleLayerIds = effectiveVisible,
								drawOrderOverrides = canvasState.drawOrderOverrides,
								dimUnselected = dimUnselected,
								highlightedLayerIds = highlightedLayerIds,
								dimmedAlphaMultiplier = dimUnselectedOpacity,
								tintLayerIds = hoverTintLayerIds,
								tintColor = hoverTintColor,
								sources = sourceImages,
							)
						}
					}

				// 3a''. Reference layers over the model, when the view asks for them there.
				if (mode == CanvasMode.EDIT && showTexture && viewOptions.referenceLayersOver && model.referenceLayerIds.isNotEmpty()) drawIntoCanvas { target ->
					ReferenceLayerPainter.paint(target.nativeCanvas, model, geometry, viewport, targetVisibleLayerIds)
				}

				// 3a'. Layout reference and density heatmap over the artwork, in canvas units.
				if (mode == CanvasMode.EDIT && viewOptions.densityHeatmap) {
					for (drawable in model.rig.puppet.drawables) {
						val layerId = model.rig.layerIdByDrawableId[drawable.id.raw] ?: continue
						if (layerId !in effectiveVisible) continue
						val value = layerDensity[layerId] ?: continue
						val mesh = drawable.mesh ?: continue
						val positions = geometry.worldPositions[drawable.id] ?: continue
						val path = androidx.compose.ui.graphics.Path()
						for (offset in mesh.indices.indices step 3) {
							val a = mesh.indices[offset]; val b = mesh.indices[offset + 1]; val c = mesh.indices[offset + 2]
							path.moveTo(viewport.x(positions[a * 2]).toFloat(), viewport.yFromWorld(positions[a * 2 + 1]).toFloat())
							path.lineTo(viewport.x(positions[b * 2]).toFloat(), viewport.yFromWorld(positions[b * 2 + 1]).toFloat())
							path.lineTo(viewport.x(positions[c * 2]).toFloat(), viewport.yFromWorld(positions[c * 2 + 1]).toFloat())
							path.close()
						}
						drawPath(path, io.github.psd2live.ui.views.texture.heatColor(io.github.psd2live.ui.state.TextureDensity.heat(value)).copy(alpha = 0.5f))
					}
				}
				// Foreground reference images are in their own live canvas above the artwork.

				// The Java2D guide pass is the software path's: with the GPU every guide is in its frame.
				val guideImage = if (gpuReady) null else guideCache.imageFor(guideKey, w, h, panShift(guideKey)) { g ->
					g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
					// Whether any section drew: an empty pass is neither converted nor composited.
					var painted = false

					// 3b. Mesh Channel (Wireframe), in software only; the GPU draws it in its frame.
					if (!gpuReady && wireItems.isNotEmpty()) {
						painted = true
						for (item in wireItems) {
							val mesh = item.drawable.mesh ?: continue
							val positions = geometry.worldPositions[item.drawable.id] ?: continue
							val strokeWidth = MeshWireframe.strokeWidth(item)
							// Opaque artwork needs a dark halo under every wire so the mesh stays readable.
							fun drawEdges(color: java.awt.Color, width: Float) {
								g.color = color
								g.stroke = BasicStroke(width)
								val edges = MeshWireframe.uniqueEdges(mesh.indices)
								for (e in edges.indices step 2) {
									val a = edges[e]
									val b = edges[e + 1]
									if (a * 2 + 1 >= positions.size || b * 2 + 1 >= positions.size) continue
									g.drawLine(
										viewport.x(positions[a * 2]).toInt(),
										viewport.yFromWorld(positions[a * 2 + 1]).toInt(),
										viewport.x(positions[b * 2]).toInt(),
										viewport.yFromWorld(positions[b * 2 + 1]).toInt(),
									)
								}
							}
							if (showTexture && !item.dimmed) drawEdges(java.awt.Color(12, 13, 16, 140), strokeWidth + 1.6f)
							drawEdges(MeshWireframe.wireColor(item), strokeWidth)
						}
					}

					// 3c. Rotation Channel (RigInformationOverlay). Same ownership as warps: the
					// editor decides which rotations show via showRotation; the Compose overlay draws
					// the interactive needle for the edit target when that toggle is on.
					if (!gpuRotationGuides && globalRotationIds.isNotEmpty()) {
						painted = true
						io.github.psd2live.core.RigInformationOverlay.paintRotations(
							g, model.rig.puppet,
							activeGuidePose,
							viewport, globalRotationIds,
							labels = informationNames,
							selectedDeformerId = selectedDeformerId,
							hoveredDeformerId = hoveredDeformerId,
							dimUnselected = dimUnselected,
						)
					}

					// Global Selection Bounding Box (across all modes if enabled).
					// The transform tool draws its own box around `editor.objects`, which is not the
					// same set as the hierarchy selection — a multi-object pick frames several layers
					// while this one frames a single layer — so letting both draw stacks two different
					// rectangles over the same artwork. The transform box wins: it is the one that is
					// dragged. Every other tool leaves this as the only selection feedback.
					if (!gpuBoxGuides && showSelectionBounds && !transformBoxOwnsSelection) {
						val primaryTone = java.awt.Color(accentArgb, true)
						val secondaryTone = java.awt.Color(colors.accent.copy(alpha = 0.60f).toArgb(), true)
						for (layerId in effectiveSelectedLayerIds) {
							val drawableId = model.rig.ownLayerIdByDrawableId.entries.firstOrNull { it.value == layerId }?.key
							val bounds = drawableId?.let(drawableBounds::get)
							if (bounds != null) {
								painted = true
								val isPrimary = layerId == selectedLayerId || effectiveSelectedLayerIds.size == 1
								val selColor = if (isPrimary) primaryTone else secondaryTone
								RigCanvasSupport.paintSelectionBounds(
									g, bounds, viewport, selColor,
									stroke = if (isPrimary) 1.5f else 1.25f,
									isDashed = false,
									cornerBracketLength = if (isPrimary) 8 else 5,
								)
							}
						}
						if (mode == CanvasMode.EDIT) {
							selectedDeformerId?.let { defId ->
								val def = model.rig.puppet.deformers.firstOrNull { it.id.raw == defId }
								if (def !is io.github.psd2live.rig.model.Deformer.Warp) {
									val bounds = deformerBounds[defId]
									if (bounds != null) {
										painted = true
										RigCanvasSupport.paintSelectionBounds(g, bounds, viewport, primaryTone, stroke = 1.5f, isDashed = false, cornerBracketLength = 8)
									}
								}
							}
						}
					}

					// Smooth hover silhouette in software path (chained boundary paths with round joins).
					if (!gpuReady && hoveredDrawables.isNotEmpty() && hoverTintColor != 0) {
						painted = true
						val hoverColor = java.awt.Color(hoverTintColor, true)
						for (drawable in hoveredDrawables) {
							val mesh = drawable.mesh ?: continue
							val positions = geometry.worldPositions[drawable.id] ?: continue
							val vertexCount = positions.size / 2
							val chains = MeshWireframe.boundaryChains(mesh.indices)
							val path = java.awt.geom.Path2D.Float()
							for (chain in chains) {
								var moved = false
								for (v in chain.vertices) {
									if (v !in 0 until vertexCount) continue
									val sx = viewport.x(positions[v * 2]).toFloat()
									val sy = viewport.yFromWorld(positions[v * 2 + 1]).toFloat()
									if (!moved) { path.moveTo(sx, sy); moved = true } else path.lineTo(sx, sy)
								}
								if (moved && chain.closed) path.closePath()
							}
							g.color = java.awt.Color(12, 13, 16, 76)
							g.stroke = BasicStroke(2.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
							g.draw(path)
							g.color = hoverColor
							g.stroke = BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
							g.draw(path)
						}
					}
					if (!gpuBoxGuides && hoveredNonWarpDeformerId != null) {
						deformerBounds[hoveredNonWarpDeformerId]?.let { bounds ->
							painted = true
							val hoverTone = java.awt.Color(colors.accent.copy(alpha = 0.68f).toArgb(), true)
							RigCanvasSupport.paintSelectionBounds(
								g, bounds, viewport, hoverTone,
								stroke = 1.25f, isDashed = false, cornerBracketLength = 5,
							)
						}
					}

					// 3d. Warp Channel (RigInformationOverlay). Which warps show is the editor's answer,
					// not this file's: the editor is what picks their corner marks, and were the two to
					// work it out separately a mark could outlive the deformer it belongs to — which is
					// exactly what it used to do.
					if (!gpuWarpGuides && warpIds.isNotEmpty()) {
						painted = true
						io.github.psd2live.core.RigInformationOverlay.paint(
							g, model.rig.puppet,
							activeGuidePose,
							viewport, warpIds,
							labels = informationNames,
							pointIndices = informationIndices,
							selectedDeformerId = selectedDeformerId,
							hoveredDeformerId = hoveredDeformerId,
							dimUnselected = dimUnselected,
							pointsById = activeWarpPoints,
						)
					}

					// 3e. Deform Paths (RigInformationOverlay). A path belongs to the part it
					// deforms, so it is drawn only while that part (or the part's deformer) is
					// selected -- an edit-time guide, never part of the Preview tab's render.
					if (!gpuReady && pathIds.isNotEmpty()) {
						painted = true
						io.github.psd2live.core.RigInformationOverlay.paintDeformPaths(
							g = g,
							model = model.rig.puppet,
							geometry = geometry,
							viewport = viewport,
							pathIds = pathIds,
							labels = false,
							pointIndices = informationIndices,
							showWidth = canvasState.pathShowWidth,
							showHardness = canvasState.pathShowHardness,
							selectedPathIds = selectedPathIds,
							hoveredPathIds = hoveredPathIds,
						)
					}
					painted
				}
				if (guideImage != null) drawImage(guideImage, topLeft = guideCache.offset)
				if (gpuReady && (informationNames || informationIndices)) {
					// guideKey misses the simulated geometry the paths follow, so the label key adds it.
					val guidePose = activeGuidePose
					val labels = guideLabels.labels(guideKey + listOf(geometry, pathIds)) {
						buildList {
							for (layer in io.github.psd2live.core.RigInformationOverlay.warpLayers(model.rig.puppet, activeWarpPoints,
								warpIds, selectedDeformerId, hoveredDeformerId, dimUnselected)) {
								if (layer.isDimmed) continue
								val p = layer.points
								val w = layer.warp
								if (informationIndices) for (i in 0 until minOf(p.size / 2, (w.rows + 1) * (w.columns + 1))) {
									add(GuideLabel(i.toString(), viewport.x(p[i * 2]).toFloat() + 3f,
										viewport.yFromWorld(p[i * 2 + 1]).toFloat() - 3f, layer.wireColor.rgb, plate = false))
								}
								if (informationNames && layer.isActive && p.size >= 2) add(GuideLabel(sanitizeDeformerLabel(w.name),
									viewport.x(p[0]).toFloat().coerceAtLeast(0f) + 3f, viewport.yFromWorld(p[1]).toFloat().coerceAtLeast(16f),
									layer.wireColor.rgb, plate = true))
							}
							if (informationIndices && pathIds.isNotEmpty()) {
								for (look in io.github.psd2live.core.RigInformationOverlay.deformPathLooks(model.rig.puppet, geometry, viewport,
										pathIds, selectedPathIds = selectedPathIds, hoveredPathIds = hoveredPathIds)) {
									if (look.isDimmed && !look.isSelected && !look.isHovered) continue
									look.screenPoints.forEachIndexed { i, (x, y) ->
										add(GuideLabel(i.toString(), x + 6f, y - 4f, -1, plate = true))
									}
								}
							}
							if (informationNames) for (needle in io.github.psd2live.core.RigInformationOverlay.rotationNeedles(model.rig.puppet,
									guidePose, viewport, globalRotationIds, selectedDeformerId, hoveredDeformerId, dimUnselected)) {
								if (needle.dimmed) continue
								add(GuideLabel(sanitizeDeformerLabel(needle.rotation.name), needle.pivot.x.coerceAtLeast(0f) + 3f,
									(needle.pivot.y - 10f).coerceAtLeast(16f), needle.color.rgb, plate = true))
							}
						}
					}
					for (label in labels) {
						val layout = guideLabelMeasurer.measure(label.text, typography.caption)
						val top = label.baseline - layout.firstBaseline
						if (label.plate) {
							val padX = 6f
							val padY = 2f
							val origin = Offset(label.x - padX, top - padY)
							val extent = Size(layout.size.width + padX * 2f, layout.size.height + padY * 2f)
							val radius = androidx.compose.ui.geometry.CornerRadius(4f, 4f)
							drawRoundRect(colors.panelElevated.copy(alpha = 0.92f), origin, extent, radius)
							drawRoundRect(colors.divider, origin, extent, radius, style = Stroke(1f))
						}
						drawText(layout, color = if (label.plate) colors.textPrimary else Color(label.argb), topLeft = Offset(label.x, top))
					}
				}
				// Session tiles sit above the mesh overlays and never write into RigPreviewModel —
				// Apply (commitPaintSession) is what publishes them to the shared preview.
				if (showTexture && paintSession != null && !paintSession.gpuPreview) {
					val scale = viewport.scale
					// Tiles are raster pixels; a dense layer's raster is stretched over its canvas rectangle.
					// Shown where the layer was moved, scaled or turned to: its frame through the layer's transform.
					val corners = paintSession.shownCorners
					if (paintSession.frame.isIdentity || paintSession.frame.isAxisAligned) {
						val ox = corners[0]; val oy = corners[1]
						val sx = paintSession.docWidth / (corners[2] - corners[0]); val sy = paintSession.docHeight / (corners[5] - corners[1])
						for (tile in paintSession.previewTiles) {
							val left = Math.round(viewport.offsetX + (ox + tile.x / sx) * scale)
							val top = Math.round(viewport.offsetY + (oy + tile.y / sy) * scale)
							val right = Math.round(viewport.offsetX + (ox + (tile.x + tile.width) / sx) * scale)
							val bottom = Math.round(viewport.offsetY + (oy + (tile.y + tile.height) / sy) * scale)
							drawImage(
								image = tile.image,
								dstOffset = androidx.compose.ui.unit.IntOffset(left.toInt(), top.toInt()),
								dstSize = androidx.compose.ui.unit.IntSize(
									(right - left).toInt().coerceAtLeast(1),
									(bottom - top).toInt().coerceAtLeast(1)
								),
								filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
							)
						}
					} else {
						// Turned: raster pixel (u, v) goes to the screen through the quad's two edges.
						val w = paintSession.docWidth.toFloat(); val h = paintSession.docHeight.toFloat()
						val matrix = androidx.compose.ui.graphics.Matrix().apply {
							this[0, 0] = (corners[2] - corners[0]) / w * scale.toFloat(); this[0, 1] = (corners[3] - corners[1]) / w * scale.toFloat()
							this[1, 0] = (corners[4] - corners[0]) / h * scale.toFloat(); this[1, 1] = (corners[5] - corners[1]) / h * scale.toFloat()
							this[3, 0] = (viewport.offsetX + corners[0] * scale).toFloat(); this[3, 1] = (viewport.offsetY + corners[1] * scale).toFloat()
						}
						withTransform({ transform(matrix) }) {
							for (tile in paintSession.previewTiles) drawImage(
								image = tile.image,
								dstOffset = androidx.compose.ui.unit.IntOffset(tile.x, tile.y),
								dstSize = androidx.compose.ui.unit.IntSize(tile.width, tile.height),
								filterQuality = androidx.compose.ui.graphics.FilterQuality.Low
							)
						}
					}
				}
			}
			// The onion skin's ghosts over the artwork, each one flattened layer faded and tinted as a whole, so meshes
			// overlapping within a ghost do not darken it. Their GPU views keep their frames while the ghost stays.
			val onion = onionFrame
			if (snapshotGeometry == null && onion != null) {
				val options = ArtworkOptions(visibleLayerIds = targetVisibleLayerIds, drawOrderOverrides = canvasState.drawOrderOverrides)
				val model = onion.model
				onion.ghosts.forEachIndexed { index, (ghost, ghostGeometry) ->
					val before = ghost.offset < 0
					val alpha = io.github.psd2live.ui.OnionSkin.alpha(ghost.offset, if (before) aids.onionBefore else aids.onionAfter, aids.onionOpacity)
					val tint = (if (before) aids.onionBeforeColor else aids.onionAfterColor).color(colors)
					if (gpuReady) {
						CanvasGpu.draw(awtWindow, "$onionKey$index", listOf(IdentityKey(model.rig.puppet), IdentityKey(model.atlas), IdentityKey(ghostGeometry), viewport, w, h, options)) {
							ArtworkDrawList.buildPlan(model, ghostGeometry, options).let { plan -> CanvasScene(w, h, viewport, model.toRenderSnapshot(), ghostGeometry, plan.draws, nodes = plan.nodes) }
						}?.let { drawGpuFrame(it, alpha = alpha, tint = tint) }
					} else if (editingPainter != null) drawIntoCanvas { target ->
						org.jetbrains.skia.Paint().use { fade ->
							fade.setAlphaf(alpha)
							fade.colorFilter = onionTintFilter(tint)
							val canvas = target.skiaCanvas
							val saved = canvas.saveLayer(org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()), fade)
							try {
								editingPainter.paint(canvas, model, ghostGeometry, viewport, visibleLayerIds = options.visibleLayerIds,
									drawOrderOverrides = canvasState.drawOrderOverrides)
							} finally { canvas.restoreToCount(saved) }
						}
					}
				}
			}
			// The reference simulation over the export: its meshes alone, faded, in one layer so they do not darken
			// where they overlap.
			if (simulationOverlay != null && snapshotGeometry == null) {
				val exported = drawnGeometry.geometry(model, activeEditGeometry,
					if (mode == CanvasMode.EDIT) activeEditPose else informationPose, null, transient = isTransientEditModel)
				val ghost = simulationGhost.geometry(exported, simulationOverlay)
				val simulatedLayers = simulationOverlay.positions.keys.mapTo(HashSet()) { model.rig.layerIdByDrawableId[it.raw] ?: it.raw }
				val options = ArtworkOptions(visibleLayerIds = targetVisibleLayerIds.filterTo(HashSet()) { it in simulatedLayers },
					drawOrderOverrides = canvasState.drawOrderOverrides)
				if (gpuReady) {
					CanvasGpu.draw(awtWindow, simulationKey, listOf(IdentityKey(model.rig.puppet), IdentityKey(model.atlas), IdentityKey(ghost), viewport, w, h, options)) {
						ArtworkDrawList.buildPlan(model, ghost, options).let { plan -> CanvasScene(w, h, viewport, model.toRenderSnapshot(), ghost, plan.draws, nodes = plan.nodes) }
					}?.let { drawGpuFrame(it, alpha = SIMULATION_GHOST_ALPHA) }
				} else if (editingPainter != null) drawIntoCanvas { target ->
					org.jetbrains.skia.Paint().use { fade ->
						fade.setAlphaf(SIMULATION_GHOST_ALPHA)
						val canvas = target.skiaCanvas
						val saved = canvas.saveLayer(org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()), fade)
						try {
							editingPainter.paint(canvas, model, ghost, viewport, visibleLayerIds = options.visibleLayerIds,
								drawOrderOverrides = canvasState.drawOrderOverrides)
						} finally { canvas.restoreToCount(saved) }
					}
				}
			}
			// One faded layer for the whole saved pose, sharing the canvas camera and visibility.
			// Composite after rendering its parts so overlapping meshes do not darken the ghost.
			if (snapshotGeometry != null && gpuReady) {
				// The GPU frame is already one flattened layer, so fading the whole of it is the ghost.
				val options = ArtworkOptions(visibleLayerIds = targetVisibleLayerIds, drawOrderOverrides = canvasState.drawOrderOverrides)
				CanvasGpu.draw(awtWindow, ghostKey, listOf(IdentityKey(model.rig.puppet), IdentityKey(model.atlas), IdentityKey(snapshotGeometry), viewport, w, h, options)) {
					ArtworkDrawList.buildPlan(model, snapshotGeometry, options).let { plan -> CanvasScene(w, h, viewport, model.toRenderSnapshot(), snapshotGeometry, plan.draws, nodes = plan.nodes) }
				}?.let { drawGpuFrame(it, alpha = 0.6f) }
			} else if (snapshotGeometry != null && editingPainter != null) drawIntoCanvas { target ->
				val key = listOf(IdentityKey(editingPainter), IdentityKey(model), IdentityKey(snapshotGeometry), viewport, w, h,
					targetVisibleLayerIds, canvasState.drawOrderOverrides)
				snapshotArtworkCache.draw(target.skiaCanvas, key, w, h) { recording ->
					org.jetbrains.skia.Paint().use { fade ->
						fade.setAlphaf(0.6f)
						val saved = recording.saveLayer(org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()), fade)
						try {
							editingPainter.paint(recording, model, snapshotGeometry, viewport,
								visibleLayerIds = targetVisibleLayerIds, drawOrderOverrides = canvasState.drawOrderOverrides)
						} finally { recording.restoreToCount(saved) }
					}
				}
			}
		}

        if (timelineSkeleton && sized && previewModel != null) {
            SkeletonPoseLayer(
                editor = editor,
                viewportFor = viewportFor,
                passive = true,
                gpu = previewGpu,
                gpuViewId = "$renderKey/skeleton",
                composited = previewHoleActive.value,
                placementOriginState = canvasOriginState,
                liveVersion = overlayLiveVersion,
                observeFallback = observeLiveFallback,
            )
        }

		if(mode == CanvasMode.EDIT && previewModel != null && snapshotGeometry == null && sized) {
            SideEffect { syncEditorViewport() }
            androidx.compose.runtime.CompositionLocalProvider(
                io.github.psd2live.ui.views.texture.LocalCanvasGestureActive provides (editor.inGesture || editor.adjustingBrush || camera.isDragging),
            ) {
            CanvasEditorOverlay(
                editor = editor,
                viewportFor = viewportFor,
                placementOrigin = canvasOrigin,
                gpu = previewGpu,
                gpuViewId = "$gpuKey/overlay",
                gpuLayer = gpuKey,
                composited = editComposited,
                placementOriginState = canvasOriginState,
                liveVersion = overlayLiveVersion,
                observeFallback = observeLiveFallback,
                viewModel = viewModel,
                keymap = canvasState.keymap,
                selectedLayerId = canvasState.selectedLayerId,
                selectedLayerIds = canvasState.selectedLayerIds,
                selectedDeformerId = canvasState.selectedDeformerId,
                showEditMesh = showEditMesh,
                meshWireframeScope = viewOptions.meshWireframeScope,
                showRotation = showRotation,
                showGuides = aids.showGuides,
                showBreadcrumb = viewOptions.showBreadcrumb,
            ) { focusRequester.requestFocus() }
            }
            CanvasContextMenu(
                editor = editor,
                expanded = showContextMenu,
                clickOffset = contextMenuOffset,
                onDismissRequest = { showContextMenu = false },
                onAction = { focusRequester.requestFocus() },
            )
            val activePie = pieMenuController.active
            if (activePie != null) {
                val pieSlices = pieSlicesFor(activePie.kind)
                val pieTitle = tr(if (activePie.kind == CanvasPieMenuKind.MODE_FOCUS) "pie.title.mode" else "pie.title.view")
                CanvasPieMenuOverlay(
                    menu = activePie,
                    title = pieTitle,
                    slices = pieSlices,
                    viewportSize = viewSize,
                    onPointerMove = { pos, deadzone ->
                        pieMenuController.onPointerMove(pos, pieSlices.size, deadzone)
                    },
                    onPrimaryClick = { pos, deadzone ->
                        val chosen = pieMenuController.onPrimaryClick(pos, pieSlices.size, deadzone)
                        pieTriggerKey = null
                        if (chosen != null) {
                            pieSlices.getOrNull(chosen)?.takeIf { it.enabled }?.onSelect?.invoke()
                        }
                        focusRequester.requestFocus()
                    },
                    onDismiss = {
                        pieMenuController.dismiss()
                        pieTriggerKey = null
                        focusRequester.requestFocus()
                    },
                )
            }
        }
		if (mode == CanvasMode.EDIT && referencesShown) {
			CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/references", editComposited, canvasOriginState,
				order = 2, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion) {
				if (!editComposited) observeLiveFallback()
				val viewport = currentViewportFor(viewSize)
				for ((reference, raster) in shownReferences()) if (!reference.under) drawReference(reference, referenceImage(raster), viewport)
				val selected = shownReferences().firstOrNull { it.first.id == selectedReferenceId }?.first
				if (selected != null && !selected.locked) drawTransformBox(
					referenceInteraction.frame(selected, viewport),
					if (referenceInteraction.active) referenceInteraction.activeHandle else referenceInteraction.hovered,
					colors, referenceHandles, pointer = referenceInteraction.pointer, active = referenceInteraction.active)
			}
		}
		// The grid, the guides and their rulers, over the artwork and its handles. Like the overlay it only redraws
		// when the camera, the options or a guide changes, never with a pose: the draw is one remembered lambda that
		// reads what it shows through states, so a recomposition hands the view the same one.
		if (mode == CanvasMode.EDIT && previewModel != null && (aids.showGrid || aids.showGuides)) {
			val aidsDrawn by rememberUpdatedState(aids)
			val guidesDrawn by rememberUpdatedState(shownGuides)
			val aidColors by rememberUpdatedState(colors)
			val rulerLabels by rememberUpdatedState(io.github.psd2live.ui.theme.LocalToolTypography.current.monoSmall)
			val editCompositedState by rememberUpdatedState(editComposited)
			val drawAids: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit = remember {
				{
					canvasOrigin.x
					if (!editCompositedState) observeLiveFallback()
					drawCanvasAids(currentViewportFor(viewSize), aidsDrawn, guidesDrawn, guideDrag, aidColors, guideLabelMeasurer, rulerLabels, rulerLabelCache)
				}
			}
			CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/aids", editComposited, canvasOriginState,
				order = 3, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion, onDraw = drawAids)
		}
		val hitArea = hitShown?.takeIf { mode == CanvasMode.PREVIEW && it in canvasState.rigEdits.hitAreas }
		if (hitArea != null && previewModel != null) {
			HitAreaHighlight(
				area = hitArea,
				model = previewModel,
				frames = frameFlow,
				pose = ::informationPose,
				viewport = { currentViewportFor(viewSize) },
				alpha = { hitAlpha.value },
				gpu = previewGpu,
				gpuViewId = "$renderKey/hitarea",
				composited = previewHoleActive.value,
				placementOriginState = canvasOriginState,
				cameraVersion = { camera.version },
				observeFallback = { camera.observeFallback() },
			)
		}
		val cubismInstallScope = androidx.compose.runtime.rememberCoroutineScope()
		val installCubismAndSelect: () -> Unit = {
			cubismInstallScope.launch(kotlinx.coroutines.Dispatchers.IO) {
				val picked = io.github.psd2live.ui.utils.NativeFilePicker.chooseCubismSdkSource() ?: return@launch
				val result = viewModel.installCubismSdk(java.nio.file.Path.of(picked), activatePreview = true)
				result.onFailure { err ->
					kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
						editor.error = tr("log.cubism.installFailed", err.message ?: err.javaClass.simpleName)
					}
				}
			}
		}
		if (mode == CanvasMode.PREVIEW && previewModel != null) {
			io.github.psd2live.ui.views.simulation.SimulationPreviewObstaclesOverlay(
				previewModel = previewModel,
				rigEdits = canvasState.rigEdits,
				simulationId = canvasState.simulationPreviewId,
				frameFlow = frameFlow,
				poseFor = ::informationPose,
				viewportFor = { currentViewportFor(viewSize) },
				gpu = if (snapshotGeometry == null) previewGpu else null,
				viewId = "$renderKey/sim-obstacles",
				holeEnabled = { previewHoleActive.value },
			)
			MotionTrajectoryOverlay(
				viewModel = viewModel,
				model = previewModel,
				pose = canvasState.parameterValues,
				locked = canvasState.lockedParameters,
				selectedLayerIds = canvasState.selectedLayerIds.ifEmpty { setOfNotNull(canvasState.selectedLayerId) },
				selectedDeformerId = canvasState.selectedDeformerId,
				gpu = if (snapshotGeometry == null) previewGpu else null,
				viewId = "$renderKey/trajectory",
				holeEnabled = { previewHoleActive.value },
			) {
				currentViewportFor(viewSize)
			}
			// The same mode menu as the edit canvas, on Preview: any other row goes back to editing.
			val (interactiveInfo, interactiveWarn) = if (interactiveActive) interactiveInfoSummary(viewModel.interactiveSnapshot) else (null to false)
			PreviewModeBar(
				editor = editor,
				statusContent = {
					PreviewFpsChip(
						camera = camera,
						previewFrameRate = previewFrameRate,
						gpu = if (snapshotGeometry == null) previewGpu else null,
						viewId = "$renderKey/fps-chip",
						holeEnabled = previewHoleActive.value,
						onMenuDismiss = { focusRequester.requestFocus() },
					)
					io.github.psd2live.ui.views.texture.BarDivider()
					PreviewPhysicsFpsChip(
						fps = canvasState.rigEdits.physicsFps,
						onSelectFps = { viewModel.setProjectFps(it); focusRequester.requestFocus() },
						onMenuDismiss = { focusRequester.requestFocus() },
					)
				},
				infoText = interactiveInfo,
				infoWarning = interactiveWarn,
				modifier = Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp),
			) { focusRequester.requestFocus() }
			if (interactiveActive) {
				PreviewInteractiveCanvasOverlay(
					previewModel = previewModel,
					rigEdits = canvasState.rigEdits,
					showColliders = viewModel.previewInteractiveShowColliders,
					showBounds = viewModel.previewInteractiveShowBounds,
					grabRadius = viewModel.previewInteractiveGrabRadius,
					interactiveTool = viewModel.previewInteractiveTool,
					hoverScreenPos = { interactiveHoverScreen },
					adjustAnchorScreen = { interactiveBrushAdjustAnchor },
					frameFlow = frameFlow,
					poseFor = ::informationPose,
					viewportFor = { currentViewportFor(viewSize) },
					gpu = if (snapshotGeometry == null) previewGpu else null,
					viewId = "$renderKey/interactive-overlay",
					holeEnabled = { previewHoleActive.value },
				)
			}
			CanvasPreviewToolbar(
				animationEnabled = canvasState.animationEnabled,
				mouseTrackingEnabled = canvasState.mouseTrackingEnabled,
				smoothMouseTracking = canvasState.smoothMouseTracking,
				physicsEnabled = canvasState.previewPhysicsEnabled,
				physicsAvailable = !canvasState.meshOnly && (canvasState.rigEdits.modifierStack != null || canvasState.generatePhysics),
				interactiveEnabled = viewModel.previewInteractiveEnabled,
				interactiveAvailable = !canvasState.meshOnly && io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable,
				runtime = previewBackend,
				advanced = previewAdvanced,
				p2lrtAvailable = io.github.psd2live.core.P2lrtPreviewSession.runtimeAvailable,
				enabled = true,
				onToggleAnimation = { viewModel.togglePreviewPlayback() },
				onToggleMouseTracking = { viewModel.setMouseTrackingEnabled(!canvasState.mouseTrackingEnabled) },
				onToggleSmoothTracking = { viewModel.setSmoothMouseTracking(!canvasState.smoothMouseTracking) },
				onTogglePhysics = { viewModel.setPreviewPhysicsEnabled(!canvasState.previewPhysicsEnabled) },
				onToggleInteractive = { viewModel.setPreviewInteractive(!viewModel.previewInteractiveEnabled) },
				onSelectRuntime = { backend, advanced ->
					if (backend == io.github.psd2live.core.PreviewBackend.P2LRT) {
						AppSettings.previewAdvanced = advanced
						viewModel.selectPreviewBackend(backend)
					} else if (io.github.psd2live.core.CubismSdkInstaller.currentStatus.installed) {
						viewModel.selectPreviewBackend(backend)
					} else {
						installCubismAndSelect()
					}
				},
			)
		}
		if (
			mode == CanvasMode.EDIT &&
				viewModel.interior.acceptsMouse(canvasState) &&
				viewModel.interior.neutralBounds != null
		) {
			val bounds = viewModel.interior.neutralBounds!!
			val local = canvasState.isolatedLayerId == canvasState.selectedLayerId
			CompositedCanvas(Modifier.fillMaxSize(), previewGpu, "$gpuKey/interior-crosshair", editComposited, canvasOriginState,
				order = 4, clear = false, layer = gpuKey, liveVersion = cameraLiveVersion) {
				if (!editComposited) observeLiveFallback()
				val vp = currentViewportFor(viewSize)
				val center =
					if (local)
						Offset(
							vp.x((bounds[0] + bounds[2]) / 2).toFloat(),
							vp.yFromWorld((bounds[1] + bounds[3]) / 2).toFloat(),
						)
					else Offset(size.width * .5f, size.height * .5f)
				drawLine(
					colors.accent,
					center - Offset(7.dp.toPx(), 0f),
					center + Offset(7.dp.toPx(), 0f),
					1.dp.toPx(),
				)
				drawLine(
					colors.accent,
					center - Offset(0f, 7.dp.toPx()),
					center + Offset(0f, 7.dp.toPx()),
					1.dp.toPx(),
				)
			}
		}
        editor.error?.let { message ->
            Row(Modifier.align(Alignment.TopCenter).padding(8.dp).widthIn(max = 600.dp)
                .background(colors.windowBackground, RoundedCornerShape(4.dp))
                .border(1.dp, colors.warning, RoundedCornerShape(4.dp)).padding(8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(message, color = colors.textPrimary, modifier = Modifier.weight(1f).padding(end = 8.dp))
                io.github.psd2live.ui.components.CompactButton(tr("dialog.close"), onClick = { editor.error = null })
            }
        }
        // Overlay: Empty hint or Stats Badge
		if (previewModel == null) {
			EmptyCanvasHint(
				enabled = !canvasState.isBusy,
				onShowStart = { viewModel.showStartPage() },
				modifier = Modifier.align(Alignment.Center),
			)
		} else {
			// Bottom-left: Preview interactive tool options bar (mirrors Edit mode's bottom-left ToolOptionsBar).
			if (mode == CanvasMode.PREVIEW && interactiveActive) {
				PreviewInteractiveBottomBar(
					viewModel = viewModel,
					state = canvasState,
					renderKey = renderKey,
					onFocusCanvas = { focusRequester.requestFocus() },
					modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 8.dp),
				)
			}
			if (mode == CanvasMode.EDIT && editor.hierarchyMode == EditHierarchyMode.SKELETON && editor.committedSkeleton == null) {
				SkeletonCreatePrompt(editor, Modifier.align(Alignment.Center))
			}
			if (mode == CanvasMode.EDIT) {
				val snapNotice by viewModel.parameterSnapNotice.collectAsState()
				androidx.compose.animation.AnimatedVisibility(
					visible = snapNotice != null,
					enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(io.github.psd2live.ui.theme.Motion.Fade,
						easing = androidx.compose.animation.core.LinearOutSlowInEasing)),
					exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(io.github.psd2live.ui.theme.Motion.Instant,
						easing = androidx.compose.animation.core.FastOutLinearInEasing)),
					modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
				) {
					val message = snapNotice ?: ""
					Row(
						modifier = Modifier
							.frostedGlass(shape = RoundedCornerShape(io.github.psd2live.ui.theme.Corners.Panel), elevation = 2.dp, alpha = 0.82f)
							.padding(horizontal = 10.dp, vertical = 5.dp),
						verticalAlignment = Alignment.CenterVertically,
					) {
						Text(
							text = message,
							style = typography.captionSmall,
							color = colors.textPrimary,
							maxLines = 1,
							overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
						)
					}
				}
			}
			// Non-final stack cursor notice: always make it obvious when the canvas is showing an upstream snapshot.
			if (mode == CanvasMode.EDIT && editor.hierarchyMode != EditHierarchyMode.PAINT && editor.geometryEditStage != "final") {
				io.github.psd2live.ui.views.texture.NoticeBanner(
					listOf(tr("canvas.editStage.notice", editor.geometryEditStageLabel(editor.geometryEditStage)) to colors.accent),
					onClose = { editor.changeGeometryEditStage("final"); focusRequester.requestFocus() },
					modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
					actions = listOf(
						tr("modifier.stage.returnFinal") to { editor.changeGeometryEditStage("final"); focusRequester.requestFocus() },
					),
				)
			}
			// Merges an earlier version made that this one makes differently: offered where the trouble shows, not only in Tools.
			if (canvasState.staleRegenerations > 0 && !canvasState.staleRegenerationsDismissed && viewModel.canUpdateGeneration(canvasState)) {
				io.github.psd2live.ui.views.texture.NoticeBanner(
					listOf(tr("canvas.staleRegeneration.message", canvasState.staleRegenerations) to colors.warning),
					onClose = { viewModel.dismissStaleRegenerations() },
					modifier = Modifier.align(Alignment.TopCenter).padding(top = 52.dp),
					actions = listOf(
						tr("menu.tools.updateGeneration") to { viewModel.updateGeneration(); focusRequester.requestFocus() },
						tr("canvas.staleRegeneration.preview") to { viewModel.previewGenerationUpdate(); focusRequester.requestFocus() },
					),
				)
			}
			// While images or a material are carried: big targets for what a drop on the canvas itself does not do.
			if (mode == CanvasMode.EDIT) {
				val selected = canvasState.selectedLayerId?.let { id -> canvasState.analysis?.source?.layers?.firstOrNull { it.id.raw == id } }
				CanvasDropTiles(viewModel, canvasId, selected?.let { it.id.raw to it.name }, Modifier.align(Alignment.BottomCenter).padding(bottom = 56.dp, start = 16.dp, end = 16.dp))
			}
			// Bottom-right: display-toggle rail (mirrors the left tool palette).
			val railPins by io.github.psd2live.ui.state.AppSettings.canvasRailFlow.collectAsState()
			CanvasViewOptionsBar(
				options = viewOptions,
				onOptionsChange = { viewModel.setCanvasViewOptions(canvasId, it, mode) },
				content = io.github.psd2live.ui.state.CanvasViewContent.of(canvasState, mode,
					skeleton = mode == CanvasMode.EDIT && editor.committedSkeleton != null),
				pins = railPins,
				inEditMode = inEditMode,
				skinWeights = editor.showSkeletonWeights,
				onSkinWeightsChange = { editor.showSkeletonWeights = it },
				aids = if (mode != CanvasMode.EDIT) null else CanvasAidsRail(
					guideCount = shownGuides.size,
					onClearGuides = { viewModel.clearCanvasGuides() },
					onRestoreGuides = viewModel.clearedCanvasGuides?.takeIf { it.first == canvasState.projectOpenGeneration }
						?.let { { viewModel.restoreClearedCanvasGuides() } },
					keyLabel = canvasState.keymap::labelFor,
					onMenuClosed = { focusRequester.requestFocus() },
				),
				interactiveOverlays = if (!interactiveActive) null else InteractiveOverlaysRail(
					showColliders = viewModel.previewInteractiveShowColliders,
					onToggleColliders = { viewModel.previewInteractiveShowColliders = !viewModel.previewInteractiveShowColliders },
					showBounds = viewModel.previewInteractiveShowBounds,
					onToggleBounds = { viewModel.previewInteractiveShowBounds = !viewModel.previewInteractiveShowBounds },
				),
				modifier = Modifier
					.align(Alignment.BottomEnd)
					.padding(end = 8.dp, bottom = 8.dp),
			)
		}
	}
	}
    }
}

/** Isolates hover cursor changes into a thin composition scope so cursor transitions never recompose the canvas. */
@Composable
private fun CanvasCursorHost(
	cursorState: State<Cursor>,
	modifier: Modifier = Modifier,
	content: @Composable BoxScope.() -> Unit,
) {
	Box(
		modifier = modifier.pointerHoverIcon(PointerIcon(cursorState.value)),
		content = content,
	)
}

/**
 * Owns the single registered [io.github.psd2live.render.CompositedView] for a native Preview hole.
 * Camera pan/zoom updates read [LiveCanvasCamera] dynamically inside [paint] without re-registering the view
 * or invalidating Compose's cached window picture.
 */
private class PreviewHoleHolder {
	private val drawScope = androidx.compose.ui.graphics.drawscope.CanvasDrawScope()
	private var camera: LiveCanvasCamera? = null
	private var model: RigPreviewModel? = null
	private var backgroundKind: CanvasBackgroundKind = CanvasBackgroundKind.CHECKER
	private var checkerboardBrush: Brush? = null
	private var solidBackground: Color = Color.Black
	private var drawDensity: androidx.compose.ui.unit.Density = androidx.compose.ui.unit.Density(1f, 1f)
	private var drawDirection: androidx.compose.ui.unit.LayoutDirection = androidx.compose.ui.unit.LayoutDirection.Ltr
	private var holeSize: Size = Size.Zero
	private var presentationOrigin: Offset = Offset.Zero

	private var registeredOrigin: Offset = Offset(Float.NaN, Float.NaN)
	private var registeredSize: Size = Size(Float.NaN, Float.NaN)
	private var cachedView: io.github.psd2live.render.CompositedView? = null

	private val paintCallback: (org.jetbrains.skia.Canvas, GpuFrame?) -> Unit = { target, frame ->
		val cam = camera
		val m = model
		val sz = holeSize
		val origin = presentationOrigin
		if (cam != null && m != null && sz.width > 0f && sz.height > 0f) {
			val vp = cam.viewport(m, IntSize(sz.width.toInt().coerceAtLeast(1), sz.height.toInt().coerceAtLeast(1)))
			drawScope.draw(drawDensity, drawDirection, target.asComposeCanvas(), sz) {
				when (backgroundKind) {
					CanvasBackgroundKind.CHECKER -> checkerboardBrush?.let { drawRect(brush = it) }
					CanvasBackgroundKind.SOLID -> drawRect(color = solidBackground)
					CanvasBackgroundKind.TRANSPARENT -> drawRect(color = TransparentCanvasFill, blendMode = BlendMode.Src)
				}
				drawCrispCanvasBoundary(vp)
				frame?.let { drawGpuFrame(it, presentationOrigin = origin) }
			}
		}
	}

	fun updateAndShow(
		gpu: io.github.psd2live.render.WindowGpu,
		viewId: String,
		forceShow: Boolean,
		camera: LiveCanvasCamera,
		model: RigPreviewModel,
		background: io.github.psd2live.ui.state.CanvasBackground,
		checkerboardBrush: Brush,
		solidBackground: Color,
		drawDensity: androidx.compose.ui.unit.Density,
		drawDirection: androidx.compose.ui.unit.LayoutDirection,
		holeSize: Size,
		presentationOrigin: Offset,
	) {
		this.camera = camera
		this.model = model
		this.backgroundKind = background.kind
		this.checkerboardBrush = checkerboardBrush
		this.solidBackground = solidBackground
		this.drawDensity = drawDensity
		this.drawDirection = drawDirection
		this.holeSize = holeSize
		this.presentationOrigin = presentationOrigin
		val geomChanged = forceShow || cachedView == null ||
			registeredOrigin != presentationOrigin || registeredSize != holeSize
		if (geomChanged) {
			registeredOrigin = presentationOrigin
			registeredSize = holeSize
			val view = io.github.psd2live.render.CompositedView(
				left = presentationOrigin.x,
				top = presentationOrigin.y,
				width = holeSize.width,
				height = holeSize.height,
				paint = paintCallback,
			)
			cachedView = view
			gpu.showView(viewId, view)
		} else {
			cachedView?.let { gpu.showView(viewId, it) }
		}
	}

	fun hide(gpu: io.github.psd2live.render.WindowGpu?, viewId: String) {
		val current = cachedView
		cachedView = null
		registeredOrigin = Offset(Float.NaN, Float.NaN)
		registeredSize = Size(Float.NaN, Float.NaN)
		if (current != null) {
			gpu?.hideView(viewId, current)
			gpu?.requestRedraw()
		} else {
			gpu?.hideView(viewId)
		}
	}
}

/** Draws a 1-physical-pixel canvas boundary aligned to `+0.5f` pixel centers so HiDPI scaling never smears it across 2-3 rows. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCrispCanvasBoundary(vp: CanvasViewport) {
	val x0 = kotlin.math.round(vp.offsetX).toFloat()
	val y0 = kotlin.math.round(vp.offsetY).toFloat()
	val x1 = kotlin.math.round(vp.offsetX + vp.canvasWidth * vp.scale).toFloat()
	val y1 = kotlin.math.round(vp.offsetY + vp.canvasHeight * vp.scale).toFloat()
	drawRect(
		color = Color(198, 205, 216, 105),
		topLeft = Offset(x0 + 0.5f, y0 + 0.5f),
		size = Size((x1 - x0 - 1f).coerceAtLeast(1f), (y1 - y0 - 1f).coerceAtLeast(1f)),
		style = Stroke(width = 1f),
	)
}

/**
 * Standard [BarChip] showing live real-time Preview FPS inside [PreviewModeBar]'s single [FloatingBar];
 * uses a fixed-width [LiveCompositedHole] (`abovePicture = true, clear = false`) so 4 Hz FPS updates neither
 * invalidate Compose's cached window picture nor trigger `FloatingBar.animateContentSize` layout passes.
 */
@Composable
private fun PreviewFpsChip(
	camera: LiveCanvasCamera,
	previewFrameRate: Int,
	gpu: io.github.psd2live.render.WindowGpu?,
	viewId: String,
	holeEnabled: Boolean,
	onMenuDismiss: () -> Unit,
) {
	var fpsMenu by remember { mutableStateOf(false) }
	val painter = remember { PreviewFpsLabelPainter() }
	val useLiveHole = gpu != null && holeEnabled && !fpsMenu
	Box {
		io.github.psd2live.ui.views.texture.BarChip(
			label = null,
			selected = false,
			open = fpsMenu,
			chevron = true,
			onClick = { fpsMenu = !fpsMenu },
			labelSlot = { tint ->
				val tintArgb = tint.toArgb()
				val currentTintArgb by rememberUpdatedState(tintArgb)
				SideEffect {
					if (useLiveHole && gpu?.composited?.value == true) gpu.requestRedraw()
				}
				LiveCompositedHole(
					modifier = Modifier.size(width = 62.dp, height = 24.dp),
					gpu = gpu,
					viewId = viewId,
					enabled = useLiveHole,
					order = 20,
					clear = false,
					abovePicture = true,
					closeables = painter,
					onFallbackDraw = {
						camera.observeFpsFallback()
						drawIntoCanvas { canvas ->
							painter.draw(
								canvas = canvas.skiaCanvas,
								fps = camera.liveFps,
								colorArgb = currentTintArgb,
								widthPx = size.width,
								heightPx = size.height,
								density = density,
								fontScale = fontScale,
							)
						}
					},
					onSkiaDraw = { skiaCanvas, widthPx, heightPx, density, fontScale ->
						painter.draw(
							canvas = skiaCanvas,
							fps = camera.liveFps,
							colorArgb = currentTintArgb,
							widthPx = widthPx,
							heightPx = heightPx,
							density = density,
							fontScale = fontScale,
						)
					},
				)
			},
		)
		io.github.psd2live.ui.views.texture.FloatingMenu(
			expanded = fpsMenu,
			onDismiss = { fpsMenu = false; onMenuDismiss() },
			width = 180.dp,
			alignment = Alignment.TopStart,
			rise = false,
		) {
			io.github.psd2live.ui.views.texture.FloatingMenuSection(tr("preview.menu.frameRate"))
			for (rate in AppSettings.previewFrameRates) {
				io.github.psd2live.ui.views.texture.FloatingMenuRadio(
					label = if (rate == 0) tr("preview.menu.frameRate.display") else tr("preview.menu.frameRate.fps", rate),
					selected = previewFrameRate == rate,
					onSelect = {
						AppSettings.previewFrameRate = rate
						fpsMenu = false
						onMenuDismiss()
					},
				)
			}
		}
	}
}

/**
 * Zero-allocation cached ClearType Skia painter for [PreviewFpsChip] (`"1111.8 FPS"` / `"-- FPS"`).
 */
private class PreviewFpsLabelPainter : AutoCloseable {
	private val paint = org.jetbrains.skia.Paint().apply { isAntiAlias = true }
	private var font: org.jetbrains.skia.Font? = null
	private var fontSizePx = -1f
	private var baselineOffset = 0f
	private var textLine: org.jetbrains.skia.TextLine? = null
	private var textBlob: org.jetbrains.skia.TextBlob? = null
	private var textWidth = 0f
	private var lastTenths = Int.MIN_VALUE
	private var lastColorArgb = 0

	fun draw(
		canvas: org.jetbrains.skia.Canvas,
		fps: Float,
		colorArgb: Int,
		widthPx: Float,
		heightPx: Float,
		density: Float,
		fontScale: Float,
	) {
		val f = ensureFont(11f * density * fontScale)
		val tenths = if (fps.isFinite() && fps > 0.05f) (fps * 10f).roundToInt() else -1
		if ((textBlob == null && textLine == null) || tenths != lastTenths) {
			textBlob?.close()
			textBlob = null
			textLine?.close()
			textLine = null
			val label = if (tenths >= 0) {
				"${tenths / 10}.${tenths % 10} FPS"
			} else {
				"-- FPS"
			}
			val shaped = org.jetbrains.skia.TextLine.make(label, f)
			textWidth = shaped.width
			val blob = shaped.textBlob
			if (blob != null) {
				textBlob = blob
				shaped.close()
			} else {
				textLine = shaped
			}
			lastTenths = tenths
		}
		if (colorArgb != lastColorArgb) {
			paint.color = colorArgb
			lastColorArgb = colorArgb
		}
		val drawX = kotlin.math.round(((widthPx - textWidth) * 0.5f).coerceAtLeast(0f))
		val baselineY = kotlin.math.round(heightPx * 0.5f + baselineOffset)
		textBlob?.let { canvas.drawTextBlob(it, drawX, baselineY, paint) }
			?: textLine?.let { canvas.drawTextLine(it, drawX, baselineY, paint) }
	}

	private fun ensureFont(sizePx: Float): org.jetbrains.skia.Font {
		val existing = font
		if (existing != null && kotlin.math.abs(sizePx - fontSizePx) < 0.05f) return existing
		existing?.close()
		val mediumStyle = org.jetbrains.skia.FontStyle(500, org.jetbrains.skia.FontWidth.NORMAL, org.jetbrains.skia.FontSlant.UPRIGHT)
		val typeface = org.jetbrains.skia.FontMgr.default.matchFamilyStyle("Microsoft YaHei UI", mediumStyle)
			?: org.jetbrains.skia.FontMgr.default.matchFamilyStyle("Segoe UI", mediumStyle)
			?: LiveSkiaFonts.uiTypeface
		val created = org.jetbrains.skia.Font(typeface, sizePx).apply {
			edging = org.jetbrains.skia.FontEdging.SUBPIXEL_ANTI_ALIAS
			isSubpixel = true
		}
		val metrics = created.metrics
		baselineOffset = -(metrics.ascent + metrics.descent) * 0.5f
		font = created
		fontSizePx = sizePx
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		lastTenths = Int.MIN_VALUE
		return created
	}

	override fun close() {
		textBlob?.close()
		textBlob = null
		textLine?.close()
		textLine = null
		font?.close()
		font = null
		paint.close()
	}
}

/**
 * Standard [BarChip] for Physics simulation rate placed right beside [PreviewFpsChip] in [PreviewModeBar].
 */
@Composable
private fun PreviewPhysicsFpsChip(
	fps: Int,
	onSelectFps: (Int) -> Unit,
	onMenuDismiss: () -> Unit,
) {
	var physicsFpsMenu by remember { mutableStateOf(false) }
	val label = tr("preview.fps", if (fps > 0) "$fps" else tr("preview.fps.unlimited"))
	Box {
		io.github.psd2live.ui.views.texture.BarChip(
			label = label,
			selected = false,
			open = physicsFpsMenu,
			chevron = true,
			onClick = { physicsFpsMenu = !physicsFpsMenu },
		)
		io.github.psd2live.ui.views.texture.FloatingMenu(
			expanded = physicsFpsMenu,
			onDismiss = { physicsFpsMenu = false; onMenuDismiss() },
			width = 160.dp,
			alignment = Alignment.TopStart,
			rise = false,
		) {
			for (choice in (io.github.psd2live.document.RigEditOverlay.FPS_CHOICES + fps).distinct()) {
				val itemText = if (choice > 0) "$choice FPS" else tr("preview.fps.unlimited")
				io.github.psd2live.ui.views.texture.FloatingMenuRadio(
					label = itemText,
					selected = choice == fps,
					onSelect = {
						physicsFpsMenu = false
						onSelectFps(choice)
					},
				)
			}
		}
	}
}

/** Caches a [RigPreviewModel] copy wrapping a live dragged [io.github.psd2live.rig.model.PuppetModel]. */
private class LiveModelMemo {
	private var base: RigPreviewModel? = null
	private var puppet: io.github.psd2live.rig.model.PuppetModel? = null
	private var cached: RigPreviewModel? = null

	fun model(base: RigPreviewModel, livePuppet: io.github.psd2live.rig.model.PuppetModel): RigPreviewModel {
		val existing = cached
		if (existing != null && this.base === base && this.puppet === livePuppet) return existing
		val next = base.copy(rig = base.rig.copy(puppet = livePuppet))
		this.base = base
		this.puppet = livePuppet
		this.cached = next
		return next
	}
}

/** Caches [descendantLayerIds] across redraws when model, deformer id, and parent overrides stay identical. */
private class DescendantLayersMemo {
	private var model: RigPreviewModel? = null
	private var parentOverrides: Map<String, String?>? = null
	private val byDeformer = HashMap<String, Set<String>>(8)

	fun get(model: RigPreviewModel, deformerId: String, parentOverrides: Map<String, String?>): Set<String> {
		if (this.model !== model || this.parentOverrides != parentOverrides) {
			this.model = model
			this.parentOverrides = parentOverrides
			byDeformer.clear()
		}
		return byDeformer.getOrPut(deformerId) { descendantLayerIds(model, deformerId, parentOverrides) }
	}
}

/** Caches drawable and deformer selection bounds across camera pan/zoom. */
private class SelectionBoundsMemo {
	private var model: RigPreviewModel? = null
	private var geometry: RigDeformedGeometry? = null
	private var cached: Pair<Map<String, Bounds>, Map<String, Bounds>> = emptyMap<String, Bounds>() to emptyMap()

	fun bounds(model: RigPreviewModel, geometry: RigDeformedGeometry): Pair<Map<String, Bounds>, Map<String, Bounds>> {
		if (this.model === model && this.geometry === geometry) return cached
		val drawable = RigCanvasSupport.boundsByDrawable(geometry)
		val deformer = RigCanvasSupport.boundsByDeformer(model, drawable)
		this.model = model
		this.geometry = geometry
		this.cached = drawable to deformer
		return cached
	}
}

/** Caches evaluated warp control points across camera pan/zoom. */
private class WarpPointsMemo {
	private var puppet: io.github.psd2live.rig.model.PuppetModel? = null
	private var pose: Map<ParameterId, Float>? = null
	private var warpIds: Set<String>? = null
	private var points: Map<String, FloatArray> = emptyMap()

	fun points(
		puppet: io.github.psd2live.rig.model.PuppetModel,
		pose: Map<ParameterId, Float>,
		warpIds: Set<String>,
	): Map<String, FloatArray> {
		if (warpIds.isEmpty()) return emptyMap()
		if (this.puppet === puppet && this.warpIds == warpIds && this.pose == pose) return points
		val next = runCatching {
			io.github.psd2live.core.RigInformationOverlay.warpPoints(puppet, pose, warpIds)
		}.getOrDefault(emptyMap())
		this.puppet = puppet
		this.pose = pose
		this.warpIds = warpIds
		this.points = next
		return next
	}
}

/** O(1) reference-identity wrapper so draw cache keys never invoke deep `PuppetModel`/`RigPreviewModel` equality on EDT. */
private class IdentityKey(val value: Any?) {
	override fun equals(other: Any?): Boolean = other is IdentityKey && value === other.value
	override fun hashCode(): Int = System.identityHashCode(value)
}

/** Caches [RigPreviewModel.toRenderSnapshot] and GPU-native [DirectSourceRenderBinding] across pan/zoom/pose frames. */
private class RenderSnapshotMemo {
	private var model: RigPreviewModel? = null
	private var snapshot: io.github.psd2live.render.RenderRigSnapshot? = null
	private var directModel: RigPreviewModel? = null
	private var directBinding: DirectSourceRenderBinding? = null

	private fun direct(model: RigPreviewModel): DirectSourceRenderBinding {
		val existing = directBinding
		if (existing != null && directModel === model) return existing
		val next = model.toDirectSourceRenderBinding()
		directModel = model
		directBinding = next
		return next
	}

	fun snapshot(model: RigPreviewModel, sourcePixels: Boolean = false): io.github.psd2live.render.RenderRigSnapshot {
		if (sourcePixels) return direct(model).snapshot
		val existing = snapshot
		if (existing != null && this.model === model) return existing
		val next = model.toRenderSnapshot()
		this.model = model
		this.snapshot = next
		return next
	}

	fun pageOverride(model: RigPreviewModel, sourcePixels: Boolean): Map<String, Int>? =
		if (sourcePixels) direct(model).pageByDrawableId else null
}

/** Caches [ArtworkDrawList.buildPlan] across pan/zoom frames. */
private class ArtworkDrawListMemo {
	private var model: RigPreviewModel? = null
	private var geometry: RigDeformedGeometry? = null
	private var options: ArtworkOptions? = null
	private var pageOverride: Map<String, Int>? = null
	private var plan: ArtworkPlan = ArtworkPlan.EMPTY

	fun build(
		model: RigPreviewModel,
		geometry: RigDeformedGeometry,
		options: ArtworkOptions,
		pageOverride: Map<String, Int>? = null,
	): ArtworkPlan {
		if (this.model === model && this.geometry === geometry && this.options == options && this.pageOverride === pageOverride) return plan
		val next = ArtworkDrawList.buildPlan(model, geometry, options, pageOverride)
		this.model = model
		this.geometry = geometry
		this.options = options
		this.pageOverride = pageOverride
		this.plan = next
		return next
	}
}

/** Caches [MeshWireframe.overlay] items across pan/zoom frames. */
private class MeshWireframeMemo {
	private var geometry: RigDeformedGeometry? = null
	private var wireKey: Any? = null
	private var showTexture: Boolean = false
	private var items: List<OverlayItem> = emptyList()

	fun items(
		geometry: RigDeformedGeometry,
		wireItems: List<WireItem>,
		wireKey: Any,
		showTexture: Boolean,
	): List<OverlayItem> {
		if (wireItems.isEmpty()) return emptyList()
		if (this.geometry === geometry && this.wireKey == wireKey && this.showTexture == showTexture) return items
		val next = MeshWireframe.overlay(geometry, wireItems, showTexture).items
		this.geometry = geometry
		this.wireKey = wireKey
		this.showTexture = showTexture
		this.items = next
		return next
	}
}

/** Caches pan-invariant GPU rig guide [OverlayItem]s keyed by `(guideContentKey, geometry, pathIds, viewport.scale)`. */
private class RigGuidesMemo {
	private var key: List<Any?>? = null
	private var cached: List<OverlayItem> = emptyList()

	fun items(key: List<Any?>, build: () -> List<OverlayItem>): List<OverlayItem> {
		if (this.key == key) return cached
		val next = build()
		this.key = key
		this.cached = next
		return next
	}
}

/** One guide's name or point index, drawn as text over the GPU frame; [baseline] as Java2D's drawString takes it. */
private class GuideLabel(val text: String, val x: Float, val baseline: Float, val argb: Int, val plate: Boolean)

/** The onion skin's ghosts and the rig they were evaluated from, which is the one they are drawn with. */
private class OnionFrame(val model: RigPreviewModel,
	val ghosts: List<Pair<io.github.psd2live.ui.OnionGhost, RigDeformedGeometry>>)


/** The guide labels laid out for one set of guide inputs, kept across redraws that change nothing they show. */
private class GuideLabelMemo {
    private var key: List<Any?>? = null
    private var labels: List<GuideLabel> = emptyList()
    fun labels(key: List<Any?>, build: () -> List<GuideLabel>): List<GuideLabel> {
        if (this.key != key) { labels = build(); this.key = key }
        return labels
    }
}


/**
 * The geometry the canvas draws, kept while its inputs stay the same: the edit tab's own, or the pose evaluated
 * here, with a live simulation's vertices laid over it.
 */
private class DrawnGeometryMemo {
    private var puppet: io.github.psd2live.rig.model.PuppetModel? = null
    private var edit: io.github.psd2live.rig.model.RigDeformedGeometry? = null
    private var pose: Map<io.github.psd2live.rig.model.ParameterId, Float>? = null
    private var simulation: Any? = null
    private var geometry: io.github.psd2live.rig.model.RigDeformedGeometry? = null

    fun geometry(
        model: RigPreviewModel,
        editGeometry: io.github.psd2live.rig.model.RigDeformedGeometry?,
        pose: Map<io.github.psd2live.rig.model.ParameterId, Float>,
        simulated: io.github.psd2live.core.sim.SimulatedFrame?,
        transient: Boolean = false,
    ): io.github.psd2live.rig.model.RigDeformedGeometry {
        val cached = geometry
        if (cached != null && puppet === model.rig.puppet && edit === editGeometry && simulation === simulated &&
            (editGeometry != null || this.pose == pose)) return cached
        val evaluated = editGeometry ?: RigCanvasSupport.evaluate(model, pose, transient = transient)
        val next = if (simulated == null) evaluated else evaluated.withWorldPositions(
            evaluated.worldPositions + simulated.positions.filterKeys { it in evaluated.worldPositions },
        )
        puppet = model.rig.puppet
        edit = editGeometry
        this.pose = pose
        simulation = simulated
        geometry = next
        return next
    }
}

/**
 * The hit area the last preview click hit, drawn over the preview as it plays: the meshes of it that count for a hit,
 * evaluated off the UI thread for each frame. Composited over the live Preview hole so pan/zoom and frame updates
 * never invalidate Compose's cached window picture.
 */
@Composable
private fun HitAreaHighlight(
	area: io.github.psd2live.document.RigHitArea,
	model: RigPreviewModel,
	frames: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.core.PreviewFrame?>,
	pose: (io.github.psd2live.core.PreviewFrame?) -> Map<io.github.psd2live.rig.model.ParameterId, Float>,
	viewport: () -> CanvasViewport,
	alpha: () -> Float,
	gpu: io.github.psd2live.render.WindowGpu? = null,
	gpuViewId: String = "",
	composited: Boolean = false,
	placementOriginState: State<Offset> = rememberUpdatedState(Offset.Zero),
	cameraVersion: () -> Long = { 0L },
	observeFallback: () -> Unit = {},
) {
	val fill = LocalToolColors.current.accent
	val currentPose by rememberUpdatedState(pose)
	val holder = remember(area, model) { HitAreaDrawnHolder() }
	val fallbackTick = remember(area, model) { androidx.compose.runtime.mutableIntStateOf(0) }
	val compositedState by rememberUpdatedState(composited)
	LaunchedEffect(area, model, frames) {
		withContext(Dispatchers.Main.immediate) {
			frames.collectLatest { frame ->
				val values = currentPose(frame)
				val next = withContext(Dispatchers.Default) {
					io.github.psd2live.core.RigHitAreas.drawn(listOf(area), model.rig.puppet, RigCanvasSupport.evaluateExact(model, values))
				}
				holder.drawn = next
				holder.version++
				if (compositedState && gpu != null && gpu.composited.value) {
					gpu.requestRedraw()
				} else {
					fallbackTick.intValue++
				}
			}
		}
	}
	CompositedCanvas(
		modifier = Modifier.fillMaxSize(),
		gpu = gpu,
		viewId = gpuViewId,
		enabled = composited,
		origin = placementOriginState,
		order = 3,
		clear = false,
		liveVersion = { cameraVersion() + holder.version },
	) {
		if (!composited) {
			observeFallback()
			fallbackTick.intValue
		}
		val view = viewport()
		val path = androidx.compose.ui.graphics.Path()
		for ((positions, indices) in holder.drawn.values) {
			for (offset in 0 until indices.size - 2 step 3) {
				val a = indices[offset]
				// Every triangle wound the same way, so overlapping ones never cancel under the non-zero fill.
				val ab = (positions[indices[offset + 1] * 2] - positions[a * 2]) * (positions[indices[offset + 2] * 2 + 1] - positions[a * 2 + 1]) -
					(positions[indices[offset + 1] * 2 + 1] - positions[a * 2 + 1]) * (positions[indices[offset + 2] * 2] - positions[a * 2])
				val b = indices[if (ab >= 0f) offset + 1 else offset + 2]; val c = indices[if (ab >= 0f) offset + 2 else offset + 1]
				path.moveTo(view.x(positions[a * 2]).toFloat(), view.yFromWorld(positions[a * 2 + 1]).toFloat())
				path.lineTo(view.x(positions[b * 2]).toFloat(), view.yFromWorld(positions[b * 2 + 1]).toFloat())
				path.lineTo(view.x(positions[c * 2]).toFloat(), view.yFromWorld(positions[c * 2 + 1]).toFloat())
				path.close()
			}
		}
		drawPath(path, fill.copy(alpha = HIT_HIGHLIGHT_ALPHA * alpha()))
	}
}

private class HitAreaDrawnHolder {
	@Volatile var drawn: Map<String, Pair<FloatArray, IntArray>> = emptyMap()
	@Volatile var version: Long = 0L
}

/** How far a preview press may move, in dp, and still count as a hit-test click rather than a pan. */
private const val HIT_CLICK_SLOP = 4f

/** The hit-area highlight: the accent's pressed strength. */
private const val HIT_HIGHLIGHT_ALPHA = 0.30f

/** How strongly the reference simulation shows over the export. */
private const val SIMULATION_GHOST_ALPHA = 0.55f

/** The export's geometry with a simulation frame's vertices in place of its meshes', kept while both stay the same. */
private class SimulationGhostMemo {
    private var exported: io.github.psd2live.rig.model.RigDeformedGeometry? = null
    private var frame: io.github.psd2live.core.sim.SimulatedFrame? = null
    private var geometry: io.github.psd2live.rig.model.RigDeformedGeometry? = null

    fun geometry(exported: io.github.psd2live.rig.model.RigDeformedGeometry, frame: io.github.psd2live.core.sim.SimulatedFrame): io.github.psd2live.rig.model.RigDeformedGeometry {
        val cached = geometry
        if (cached != null && this.exported === exported && this.frame === frame) return cached
        val next = exported.withWorldPositions(exported.worldPositions + frame.positions.filterKeys { it in exported.worldPositions })
        this.exported = exported; this.frame = frame; geometry = next
        return next
    }
}

/** The Java2D guide pass is rebuilt only when this canvas's visible inputs change. */
private class CanvasGuideImageCache {
    private var key: List<Any?>? = null
    private var image: ImageBitmap? = null
    private var built = false
    /** Reused between rebuilds: a canvas-sized allocation per hover change or pan step adds up. */
    private var buffer: BufferedImage? = null
    private var shift: PanShift? = null
    /** Where the last image goes this frame: shifted by the pan since it was drawn, or in place. */
    var offset: Offset = Offset.Zero
        private set

    /** The guides for [key], or null when [paint] drew nothing, so there is nothing to composite. */
    fun imageFor(key: List<Any?>, width: Int, height: Int, pan: PanShift? = null, paint: (Graphics2D) -> Boolean): ImageBitmap? {
        val cached = shift
        if (pan != null && pan.panning && cached != null && built && cached.stableKey == pan.stableKey) {
            offset = Offset((pan.offsetX - cached.offsetX).toFloat(), (pan.offsetY - cached.offsetY).toFloat())
            return image
        }
        offset = Offset.Zero
        if (!built || this.key != key) {
            val buffer = buffer?.takeIf { it.width == width && it.height == height }
                ?: BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE).also { buffer = it }
            java.util.Arrays.fill((buffer.raster.dataBuffer as java.awt.image.DataBufferInt).data, 0)
            val graphics = buffer.createGraphics()
            try {
                image = if (paint(graphics)) buffer.toImageBitmapFast() else null
                this.key = key
                shift = pan
                built = true
            } catch (_: Exception) {
                // A bad guide frame must not escape into composition and stop this canvas.
            } finally {
                graphics.dispose()
            }
        }
        return image
    }
}

private class ActualFpsCounter {
	private var windowStartNanos = 0L
	private var frames = 0

	fun record(nowNanos: Long): Float? {
		if (windowStartNanos == 0L) {
			windowStartNanos = nowNanos
			return null
		}
		frames++
		val elapsed = nowNanos - windowStartNanos
		if (elapsed < 250_000_000L) return null
		val measured = (frames * 1_000_000_000.0 / elapsed).toFloat()
		windowStartNanos = nowNanos
		frames = 0
		return measured
	}

	fun reset() {
		windowStartNanos = 0L
		frames = 0
	}
}

private val TransparentCanvasFill = Color(0f, 0f, 0f, 1f / 255f)

/** How long the camera must rest before a wheel zoom is written into the document. */
private const val CAMERA_PERSIST_DELAY_MILLIS = 250L

private fun opaqueColor(rgb: Int): Color = Color(0xFF000000L or (rgb.toLong() and 0xFFFFFF))

private fun createCheckerboardBrush(light: Color, dark: Color, cellSize: Int = 14): Brush {
	val tileSize = cellSize * 2
	val tile = BufferedImage(tileSize, tileSize, BufferedImage.TYPE_INT_ARGB)
	val graphics = tile.createGraphics()
	try {
		graphics.color = java.awt.Color(light.toArgb(), true)
		graphics.fillRect(0, 0, tileSize, tileSize)
		graphics.color = java.awt.Color(dark.toArgb(), true)
		graphics.fillRect(cellSize, 0, cellSize, cellSize)
		graphics.fillRect(0, cellSize, cellSize, cellSize)
	} finally {
		graphics.dispose()
	}
	return RepeatedImageBrush(tile.toImageBitmapFast())
}

private class RepeatedImageBrush(private val image: ImageBitmap) : ShaderBrush() {
	override fun createShader(size: Size): Shader = ImageShader(
		image = image,
		tileModeX = TileMode.Repeated,
		tileModeY = TileMode.Repeated,
	)
}

internal fun descendantLayerIds(model: RigPreviewModel, deformerId: String, parentOverrides: Map<String, String?>): Set<String> {
	val deformerById = model.rig.puppet.deformers.associateBy { it.id.raw }
	val drawableById = model.rig.puppet.drawables.associateBy { it.id.raw }
	val layerByDrawable = model.rig.layerIdByDrawableId

	val targetDeformers = mutableSetOf(deformerId)
	var changed = true
	while (changed) {
		changed = false
		for (def in model.rig.puppet.deformers) {
			val defId = def.id.raw
			if (defId !in targetDeformers) {
				val p = parentOverrides[defId] ?: def.parent?.raw
				if (p in targetDeformers) {
					targetDeformers.add(defId)
					changed = true
				}
			}
		}
	}

	val result = mutableSetOf<String>()
	for (drawable in model.rig.puppet.drawables) {
		val drawId = drawable.id.raw
		val p = parentOverrides[drawId] ?: drawable.parentDeformerId?.raw
		if (p in targetDeformers) {
			val layerId = layerByDrawable[drawId]
			if (layerId != null) result.add(layerId)
		}
	}
	return result
}

private fun computeEditorViewport(model: RigPreviewModel, size: IntSize, zoom: Double, panX: Double, panY: Double, margin: Int=34): CanvasViewport {
    val width=model.analysis.source.widthPx.toFloat().coerceAtLeast(1f)
    val height=model.analysis.source.heightPx.toFloat().coerceAtLeast(1f)
    val fit=minOf((size.width-margin*2).coerceAtLeast(1)/width.toDouble(),(size.height-margin*2).coerceAtLeast(1)/height.toDouble())
    val scale=fit*zoom
    return CanvasViewport(scale,(size.width-width*scale)*0.5+panX,(size.height-height*scale)*0.5+panY,width,height)
}


/** An onion-skin ghost's colour: [tint] laid over the artwork's own colours, its coverage kept. */
private fun onionTintFilter(tint: Color): org.jetbrains.skia.ColorFilter =
	org.jetbrains.skia.ColorFilter.makeBlend(tint.copy(alpha = ONION_TINT).toArgb(), org.jetbrains.skia.BlendMode.SRC_ATOP)

/** How much of its colour an onion-skin ghost takes over the artwork's. */
private const val ONION_TINT = 0.6f

/**
 * Draws a GPU frame at the origin: the top-left [GpuFrame.width] × [GpuFrame.height] texels of its texture, faded
 * to [alpha] and, for an onion-skin ghost, washed with [tint].
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGpuFrame(frame: GpuFrame, alpha: Float = 1f, tint: Color? = null, presentationOrigin: Offset? = null) {
	drawIntoCanvas { canvas ->
		val rect = org.jetbrains.skia.Rect.makeWH(frame.width.toFloat(), frame.height.toFloat())
		val paint = if (alpha < 1f || tint != null) org.jetbrains.skia.Paint().apply {
			setAlphaf(alpha)
			if (tint != null) colorFilter = onionTintFilter(tint)
		} else null
		try {
			canvas.nativeCanvas.drawImageRect(frame.image, rect, rect, org.jetbrains.skia.SamplingMode.DEFAULT, paint, true)
            io.github.psd2live.render.WindowFramePresentation.consume(frame, presentationOrigin?.x, presentationOrigin?.y)
		} finally {
			paint?.close()
		}
	}
}

private fun combineLiveVersions(a: Long, b: Long, c: Long): Long =
	(a * 31L + b) * 31L + c

private fun combineLiveVersions(a: Long, b: Long, c: Long, d: Long): Long =
	((a * 31L + b) * 31L + c) * 31L + d

private fun combineLiveVersions(a: Long, b: Long, c: Long, d: Long, e: Long): Long =
	(((a * 31L + b) * 31L + c) * 31L + d) * 31L + e

private val MODIFIER_ID_SUFFIX_REGEX = Regex("\\s*\\[modifier:[^\\]]*]\\s*")

private fun sanitizeDeformerLabel(name: String, maxChars: Int = 24): String {
	val cleaned = MODIFIER_ID_SUFFIX_REGEX.replace(name, " ").trim().ifEmpty { name.trim() }
	return if (cleaned.length <= maxChars) cleaned else cleaned.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
}

/**
 * Controls whether read-only Preview Mesh wireframes (for non-edited / object-level / hovered meshes)
 * render on the edit canvas. Requires [showPreviewMesh] == true (default OFF) and [scope] != OFF.
 */
internal fun shouldRenderPreviewMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	showPreviewMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean {
	if (!showPreviewMesh || scope == MeshWireframeScope.OFF) return false
	return when (hierarchyMode) {
		EditHierarchyMode.DEFORM,
		EditHierarchyMode.SELECT,
		EditHierarchyMode.EDIT,
		EditHierarchyMode.SIMULATE -> true
		else -> false
	}
}

/**
 * Controls whether editable ArtMesh wireframes & vertices render in [CanvasEditorOverlay] for the
 * actively focused mesh(es) in Element Focus, Rest Mesh EDIT, or SIMULATE mode.
 * Respects [showEditMesh] (default ON, toggleable OFF when the user wants a clean view while editing).
 */
internal fun shouldRenderEditMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	focusLevel: CanvasFocusLevel,
	showEditMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean {
	if (!showEditMesh) return false
	if (hierarchyMode == EditHierarchyMode.EDIT) return true
	if (scope == MeshWireframeScope.OFF) return false
	return when (hierarchyMode) {
		EditHierarchyMode.SIMULATE -> true
		EditHierarchyMode.DEFORM -> focusLevel == CanvasFocusLevel.ELEMENT
		else -> false
	}
}

/**
 * Resolves whether any ArtMesh wireframe renders for the active mode given both purpose-based toggles
 * ([showPreviewMesh] for read-only reference wireframes, [showEditMesh] for actively edited meshes).
 */
internal fun shouldRenderMeshWireframe(
	hierarchyMode: EditHierarchyMode,
	focusLevel: CanvasFocusLevel,
	showPreviewMesh: Boolean,
	showEditMesh: Boolean,
	scope: MeshWireframeScope = MeshWireframeScope.ELEMENT_AND_EDIT,
): Boolean = shouldRenderPreviewMeshWireframe(hierarchyMode, showPreviewMesh, scope) ||
	shouldRenderEditMeshWireframe(hierarchyMode, focusLevel, showEditMesh, scope)

/**
 * Resolves the complete set of selected layer IDs for highlight/solo/dim/bounds feedback so
 * multi-selection always highlights EVERY selected object instead of only the primary [selectedLayerId].
 */
internal fun effectiveSelectedLayerIds(
	allowSelectionChrome: Boolean,
	mode: CanvasMode,
	editorObjectMode: Boolean,
	editorObjects: Set<String>,
	selectedLayerId: String?,
	selectedLayerIds: Set<String>,
): Set<String> {
	if (!allowSelectionChrome) return emptySet()
	if (mode == CanvasMode.EDIT && editorObjectMode && editorObjects.isNotEmpty()) return editorObjects
	if (selectedLayerIds.isNotEmpty()) return selectedLayerIds
	if (selectedLayerId != null) return setOf(selectedLayerId)
	return emptySet()
}
