package io.github.psd2live.ui

import io.github.psd2live.document.*
import io.github.psd2live.core.RigInformationOverlay

import io.github.psd2live.core.RigCanvasSupport

import io.github.psd2live.document.CanvasViewport

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.psd2live.core.*
import io.github.psd2live.core.scene.SceneBezierEdits
import io.github.psd2live.core.scene.SceneCommandApplier
import io.github.psd2live.document.transform
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.tutorial.expandShortcutMarkup
import io.github.psd2live.ui.state.*
import io.github.psd2live.ui.utils.toImageBitmapFast
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.MeshEdgeRole
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshManualOps
import io.github.psd2live.rig.edit.MeshMeshingOps
import io.github.psd2live.rig.edit.MeshShapes
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.eval.*
import io.github.psd2live.rig.model.buildRigDeformerWorlds
import io.github.psd2live.rig.model.RigDeformedGeometry
import io.github.psd2live.rig.model.*
import java.awt.image.BufferedImage
import kotlin.math.*

internal class CanvasEditor(
    val viewModel: PSD2LiveViewModel,
    internal val workspaceId: String = viewModel.state.value.activeWorkspace.id,
    internal val canvasId: String = viewModel.state.value.activeCanvas.id,
) {
	/**
	 * The skeleton is a target of its own, like a drawable or a deformer: Object mode picks it and Skeleton
	 * mode poses or reshapes it. It is kept on this canvas rather than in the document selection because
	 * the armature is one per project; picking a layer or deformer anywhere drops it.
	 */
	var skeletonSelected by mutableStateOf(false)
		internal set

    /**
     * Monotonic version counter bumped only when live artwork/puppet/hover-tint visuals change
     * (e.g. [preview], [gesturePuppet], [hoveredLayerId], [hoveredDeformerId]), keeping cursor/overlay-only
     * motion from re-recording the artwork pass.
     */
    @Volatile var artDrawVersion: Long = 0L
        internal set

    /**
     * Monotonic version counter bumped on every live overlay or artwork visual change (cursor, marquee,
     * transform box drag bounds/angle, skeleton handles, plus every [artDrawVersion] bump).
     */
    @Volatile var overlayDrawVersion: Long = 0L
        internal set

    /** True while the owning canvas viewport is actively rendering through [CompositedCanvas] on the GPU. */
    @Volatile internal var canvasComposited: Boolean = false
    /** True while an active non-composited Compose viewport drives [onFrameBegin] via [observeLiveDrawFallback]. */
    @Volatile internal var hasFallbackFrameDriver: Boolean = false

    internal val liveDrawFallbackTick = mutableIntStateOf(0)
    @Volatile internal var suppressLiveRedrawRequest = false
    @Volatile internal var batchingOverlayDepth = 0
    @Volatile internal var batchedOverlayDirty = false
    @Volatile internal var batchedArtDirty = false

    @Volatile internal var hoverEvaluatedThisFrame = false
    @Volatile internal var hasPendingHoverState = false
    @Volatile internal var pendingHoverPos: Offset = Offset.Zero
    @Volatile internal var pendingHoverViewport: CanvasViewport? = null
    @Volatile internal var pendingHoverCtrl: Boolean = false
    @Volatile internal var pendingHoverShift: Boolean = false
    @Volatile internal var flushingHover = false

    internal val hasCoalescedHover: Boolean get() = hasPendingHoverState
    internal var onHoverFlushed: (() -> Unit)? = null

    /** Observed inside non-composited fallback draws so software/headless rendering tracks live edits. */
    internal fun observeLiveDrawFallback(): Int = liveDrawFallbackTick.intValue

    internal fun notifyArtDraw() = notifyArtDrawImpl()
    internal fun notifyOverlayDraw() = notifyOverlayDrawImpl()
    /**
     * Called once per rendered frame before evaluating [artDrawVersion] / [overlayDrawVersion] so intra-frame
     * pointer hover samples coalesce to at most one hit-test per frame with zero 1-frame visual lag.
     */
    @Volatile internal var dragEvaluatedThisFrame = false
    @Volatile internal var hasPendingDragState = false
    @Volatile internal var pendingDragPos: Offset = Offset.Zero
    @Volatile internal var pendingDragViewport: CanvasViewport? = null
    @Volatile internal var pendingDragShift = false
    @Volatile internal var pendingDragAlt = false
    @Volatile internal var pendingDragCtrl = false
    internal var flushingDrag = false

    internal fun onFrameBegin() = onFrameBeginImpl()
    internal var skeletonEditing by mutableStateOf(false)
    internal var skeletonGestureActive by mutableStateOf(false)
        internal set
    internal val skeletonGestureSpecChannel = kotlinx.coroutines.channels.Channel<io.github.psd2live.document.SkeletonSpec?>(
        kotlinx.coroutines.channels.Channel.CONFLATED,
    )
    @Volatile internal var gestureSpecBacking: io.github.psd2live.document.SkeletonSpec? = null
    internal var gestureSpec: io.github.psd2live.document.SkeletonSpec?
        get() = gestureSpecBacking
        internal set(value) {
            if (gestureSpecBacking !== value) {
                gestureSpecBacking = value
                skeletonGestureSpecChannel.trySend(value)
                notifyOverlayDraw()
            }
        }
    @Volatile internal var gesturePuppetBacking: PuppetModel? = null
    internal var gesturePuppet: PuppetModel?
        get() = gesturePuppetBacking
        set(value) {
            if (gesturePuppetBacking !== value) {
                gesturePuppetBacking = value
                notifyArtDraw()
            }
        }
    internal var skeletonGestureState: String? = null
    val skeletonDraft get() = if (skeletonEditing) gestureSpec ?: committedSkeleton else null

	internal val boneSelection = BoneSelection()
	val selectedBoneIds: Set<String> get() = boneSelection.ids
	val selectedBoneId: String? get() = boneSelection.primary
	var skeletonEditSubTool by mutableStateOf(SkeletonEditSubTool.EDIT)
	var skeletonPoseSubTool by mutableStateOf(SkeletonPoseSubTool.AUTO)
	var transformBoneDescendants by mutableStateOf(false)
	var editBonesSymmetrically by mutableStateOf(false)
	var transferCopiedBoneBindings by mutableStateOf(false)
	var pendingSkeletonDrawableIds by mutableStateOf<Set<String>>(emptySet())
		internal set
	var skeletonWeightDrawableId by mutableStateOf<String?>(null)
		internal set
	var skeletonWeightSourceId by mutableStateOf<String?>(null)
	var skeletonWeightBrushMode by mutableStateOf(io.github.psd2live.core.SkeletonWeightBrushMode.ADD)
	var skeletonWeightRadius by mutableStateOf(40f)
	var skeletonWeightStrength by mutableStateOf(0.2f)
	var skeletonWeightReplaceValue by mutableStateOf(1f)
	var skeletonWeightInfluences by mutableStateOf(2)
	var skeletonWeightCutoff by mutableStateOf(0.001f)
	var skeletonWeightTransferMode by mutableStateOf(io.github.psd2live.core.SkeletonWeightTransferMode.INTERPOLATE)
	var skeletonWeightTransferTolerance by mutableStateOf(10f)
	var mirrorSkeletonWeights by mutableStateOf(false)
	var skeletonWeightBoneMapping by mutableStateOf<Map<String, String>>(emptyMap())
		internal set

	/** The armature the panels show: the edit in progress, else the authored one. */
	val currentSkeleton: io.github.psd2live.document.SkeletonSpec? get() = skeletonDraft ?: committedSkeleton

	/** The authored armature, enabled or not, once it has bones. */
	val committedSkeleton: io.github.psd2live.document.SkeletonSpec?
		get() = state.rigEdits.skeleton?.takeIf { it.bones.isNotEmpty() }
			?: state.previewModel?.config?.rigEdits?.skeleton?.takeIf { it.bones.isNotEmpty() }

    fun selectSkeleton(boneId: String? = null) = selectSkeletonImpl(boneId)
    fun deselectSkeleton() = deselectSkeletonImpl()
    fun beginSkeletonEdit() = beginSkeletonEditImpl()
	/** An armature is being proposed and written; the create button waits for it. */
	var skeletonCreating by mutableStateOf(false)
		internal set

    fun createSkeleton() = createSkeletonImpl()
    fun deleteSkeleton() = deleteSkeletonImpl()
    fun beginSkeletonPose() = beginSkeletonPoseImpl()
	/** Proposes an armature from the layers' tags when the project has none yet. */
	internal var skeletonEntrySerial = 0L

	/** The mode Skeleton mode was entered from, where cancelling an edit of a disabled armature returns. */
	internal var modeBeforeSkeleton: EditHierarchyMode? = null

    fun beginSkeletonGesture() = beginSkeletonGestureImpl()
    fun endSkeletonGesture(commit: Boolean) = endSkeletonGestureImpl(commit)
    fun commitSkeletonDraft() = commitSkeletonDraftImpl()
    fun finishSkeletonEdit() = finishSkeletonEditImpl()
    fun cancelSkeletonEdit() = cancelSkeletonEditImpl()
    fun setSkeletonEnabled(enabled: Boolean) = setSkeletonEnabledImpl(enabled)
    fun selectBone(id: String?, additive: Boolean = false) = selectBoneImpl(id, additive)
    fun selectBones(ids: Set<String>, additive: Boolean = false) = selectBonesImpl(ids, additive)
    fun transformSelectedBones(dx: Float = 0f, dy: Float = 0f, degrees: Float = 0f, scale: Float = 1f) = transformSelectedBonesImpl(dx, dy, degrees, scale)
    fun selectSkeletonBindingDrawables(ids: Set<String>, additive: Boolean = false) = selectSkeletonBindingDrawablesImpl(ids, additive)
    fun toggleSkeletonBindingDrawable(id: String) = toggleSkeletonBindingDrawableImpl(id)
    fun applySkeletonBindingBatch(unbind: Boolean = false) = applySkeletonBindingBatchImpl(unbind)
    fun selectSkeletonWeightDrawable(id: String?) = selectSkeletonWeightDrawableImpl(id)
    fun activeSkeletonWeights() : io.github.psd2live.document.SkeletonWeightMap? = activeSkeletonWeightsImpl()
    fun prepareSkeletonWeightStroke() : Boolean = prepareSkeletonWeightStrokeImpl()
    fun paintSkeletonWeights(pos: Offset, viewport: CanvasViewport) = paintSkeletonWeightsImpl(pos, viewport)
    fun gradientSkeletonWeights(start: Offset, end: Offset, viewport: CanvasViewport, initial: io.github.psd2live.document.SkeletonSpec) = gradientSkeletonWeightsImpl(start, end, viewport, initial)
    fun cleanupSkeletonWeights() = cleanupSkeletonWeightsImpl()
	fun resetSkeletonWeights() { skeletonWeightDrawableId?.let { id -> if (skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.ClearWeights(id)) } }

	fun setSkeletonWeightBoneMapping(source: String, target: String) { skeletonWeightBoneMapping = skeletonWeightBoneMapping + (source to target) }

    fun effectiveSkeletonWeightBoneMapping() : Map<String, String> = effectiveSkeletonWeightBoneMappingImpl()
    fun skeletonWeightTransferPreview() : io.github.psd2live.core.SkeletonManualWeights.Transfer? = skeletonWeightTransferPreviewImpl()
    fun applySkeletonWeightTransfer() = applySkeletonWeightTransferImpl()
	fun setBoneSymmetryAxis(x: Float) { if (x.isFinite() && skeletonDraft != null) editSkeletonDraft(SkeletonDraftIntent.SymmetryAxis(x)) }

	/** Match opposite-side layers only when their semantic/name match identifies one drawable. */
	fun boneMirrorDrawables(): Map<String, String> = state.previewModel?.let(SkeletonDraftEdits::mirrorDrawables).orEmpty()

    fun duplicateSelectedBones(mirror: Boolean = false) = duplicateSelectedBonesImpl(mirror)
    fun subdivideSelectedBone(segments: Int) = subdivideSelectedBoneImpl(segments)
    fun dissolveSelectedBone() = dissolveSelectedBoneImpl()
    fun renameBone(id: String, name: String) = renameBoneImpl(id, name)
    fun setSelectedBoneParent(parentId: String?, connect: Boolean = false) = setSelectedBoneParentImpl(parentId, connect)
    fun moveBoneJoint(id: String, end: io.github.psd2live.document.BoneEnd, x: Float, y: Float) = moveBoneJointImpl(id, end, x, y)
    fun setBoneBlendWidth(width: Float?) = setBoneBlendWidthImpl(width)
    fun setBonesFlex(enabled: Boolean) = setBonesFlexImpl(enabled)
    fun straightenSelectedChain(enabled: Boolean) = straightenSelectedChainImpl(enabled)
    fun setBoneLimits(min: Float, max: Float) = setBoneLimitsImpl(min, max)
	/** The skeleton the rig was built with, which is what the pose tool drives. */
	val bakedSkeleton: io.github.psd2live.document.SkeletonSpec?
		get() = (ikTargetPoseDraft ?: state.previewModel?.config?.rigEdits?.skeleton)?.takeIf { it.enabled }

	/** Bone under the pointer while the pose tool is armed, and the bone being dragged. */
	@Volatile internal var poseHoverBacking: BoneHit? = null
	var poseHover: BoneHit?
		get() { flushPendingHover(); return poseHoverBacking }
		set(value) { if (poseHoverBacking != value) { poseHoverBacking = value; notifyOverlayDraw() } }
	var poseDrag by mutableStateOf<BoneHit?>(null)
	internal var draggingIkTargetId: String? = null
	internal var ikTargetDragOrigin: io.github.psd2live.document.SkeletonSpec? = null
	internal var ikTargetDragValues: Map<ParameterId, Float>? = null
	internal var ikTargetPoseDraft: io.github.psd2live.document.SkeletonSpec? = null

	/** Whether the pose tool shades each skinned mesh by the bones it follows. */
	var showSkeletonWeights by mutableStateOf(false)

	internal var posedCache: Triple<PuppetModel, Map<ParameterId, Float>, List<PosedBone>>? = null
	internal var posedCacheSpec: io.github.psd2live.document.SkeletonSpec? = null

    fun posedBones() : List<PosedBone> = posedBonesImpl()
    fun beginPose(pos: Offset, viewport: CanvasViewport) : Boolean = beginPoseImpl(pos, viewport)
    fun dragPose(pos: Offset, viewport: CanvasViewport, ik: Boolean) = dragPoseImpl(pos, viewport, ik)
    fun endPose() = endPoseImpl()
    fun posing() : Boolean = posingImpl()
    fun inlinePoseAvailable(): Boolean = state.showSkeleton && bakedSkeleton != null && isRigMode

    fun resetSkeletonPose() = resetSkeletonPoseImpl()
    fun saveSkeletonPose(name: String) = saveSkeletonPoseImpl(name)
    fun applySavedSkeletonPose(name: String) = applySavedSkeletonPoseImpl(name)
    fun deleteSavedSkeletonPose(name: String) = deleteSavedSkeletonPoseImpl(name)
    fun setSelectedBoneIk(settings: io.github.psd2live.document.SkeletonIkSettings) = setSelectedBoneIkImpl(settings)
    fun pinSelectedBone() = pinSelectedBoneImpl()
    fun updateIkTarget(id: String, target: io.github.psd2live.document.SkeletonIkTarget?) = updateIkTargetImpl(id, target)
    fun bindDrawableToSelectedBone(drawableId: String) = bindDrawableToSelectedBoneImpl(drawableId)
    fun unbindSkeletonDrawable(drawableId: String) = unbindSkeletonDrawableImpl(drawableId)
    fun addBone() = addBoneImpl()
    fun createBone(headX: Float, headY: Float, tailX: Float, tailY: Float, parentId: String? = null) = createBoneImpl(headX, headY, tailX, tailY, parentId)
    fun removeSelectedBone() = removeSelectedBoneImpl()
    fun setOptionalSkeletonChain(role: io.github.psd2live.document.BoneRole, enabled: Boolean) = setOptionalSkeletonChainImpl(role, enabled)
    val state: PSD2LiveState
        get() = viewModel.uiState.value.forCanvas(canvasId, workspaceId, CanvasMode.EDIT)
    internal fun selectLayer(id: String?) = selectLayerImpl(id)
    // Hover is an input-frame detail. Keeping it non-snapshot on this editor prevents a mouse move in one
    // canvas from emitting a document-wide state update or recomposing the viewport.
    @Volatile internal var hoveredLayerIdBacking: String? = null
    var hoveredLayerId: String?
        get() { flushPendingHover(); return hoveredLayerIdBacking }
        internal set(value) { hoveredLayerIdBacking = value }
    @Volatile internal var hoveredDeformerIdBacking: String? = null
    var hoveredDeformerId: String?
        get() { flushPendingHover(); return hoveredDeformerIdBacking }
        internal set(value) { hoveredDeformerIdBacking = value }

    var viewport: CanvasViewport? = null
    var tool by mutableStateOf(CanvasTool.SELECT)

    // Top-right Hierarchy & Level state
    internal var hierarchyModeState by mutableStateOf(EditHierarchyMode.DEFORM)

    /** True when the canvas is in the unified Rig workspace (DEFORM, or legacy SELECT alias). */
    val isRigMode: Boolean
        get() = hierarchyModeState == EditHierarchyMode.DEFORM || hierarchyModeState == EditHierarchyMode.SELECT

    /** Every mode change, whichever path makes it, brings up that mode's own display toggles. */
    var hierarchyMode: EditHierarchyMode
        get() = hierarchyModeState
        set(value) {
            val normalized = if (value == EditHierarchyMode.SELECT) EditHierarchyMode.DEFORM else value
            if (normalized == hierarchyModeState) return
            hierarchyModeState = normalized
            focusLevel = CanvasFocusLevel.OBJECT
            dismissPickMenu()
            if (normalized != EditHierarchyMode.DEFORM) lastWorkMode = normalized
            viewModel.switchHierarchyModeView(normalized, canvasId, workspaceId)
        }

    /** Two-level focus granularity inside Rig (DEFORM) mode: Object Focus vs Element Focus. */
    var focusLevel by mutableStateOf(CanvasFocusLevel.OBJECT)
        internal set

    /** True when editing vertices/handles/paths in-place in Rig (DEFORM) mode without entering Rest EDIT mode. */
    val inElementFocus: Boolean
        get() = isRigMode && focusLevel == CanvasFocusLevel.ELEMENT

    /** True when operating on whole ArtMeshes / Warps / Rotations in Rig (DEFORM) mode. */
    val inObjectFocus: Boolean
        get() = isRigMode && focusLevel == CanvasFocusLevel.OBJECT

    /** Floating Alt+Click overlap Pick Menu state, null when closed. */
    var pickMenu by mutableStateOf<PickMenuState?>(null)
        internal set

    /** Candidate currently hovered inside [pickMenu], driving live canvas outline preview. */
    internal var pickMenuHoveredState by mutableStateOf<HierarchyPick?>(null)
    var pickMenuHovered: HierarchyPick?
        get() = pickMenuHoveredState
        set(value) {
            if (pickMenuHoveredState != value) {
                pickMenuHoveredState = value
                notifyOverlayDraw()
            }
        }

    /** Transient pill feedback on canvas (e.g. Ctrl+Click penetrate step `2/4: FrontHair`). */
    var transientFeedback by mutableStateOf<CanvasTransientFeedback?>(null)
        internal set

    internal var lastCtrlPickPos: Offset? = null
    internal var lastCtrlPickIndex: Int = -1
    internal var lastCtrlPickCandidates: List<String> = emptyList()

    internal val springLatch = SpringLoadedToolLatch()
    internal var pendingSpringRestoreTool: CanvasTool? = null

    fun enterElementFocus() : Boolean = enterElementFocusImpl()
    fun exitElementFocus() : Boolean = exitElementFocusImpl()
    internal fun ensureValidElementFocus() : Boolean = ensureValidElementFocusImpl()
    fun toggleFocusLevel() : Boolean = toggleFocusLevelImpl()
    fun dismissPickMenu() = dismissPickMenuImpl()
    fun selectPickCandidate(candidate: PickCandidate) = selectPickCandidateImpl(candidate)
    fun clearTransientFeedback() = clearTransientFeedbackImpl()
    fun onSpringLoadedKeyDown(action: ShortcutAction, nowMs: Long = System.currentTimeMillis()) : Boolean = onSpringLoadedKeyDownImpl(action, nowMs)
    fun onSpringLoadedKeyUp(action: ShortcutAction, nowMs: Long = System.currentTimeMillis()) : Boolean = onSpringLoadedKeyUpImpl(action, nowMs)
    fun clearSpringLatch() = clearSpringLatchImpl()
    fun handleEscape() : EscapeStage = handleEscapeImpl()
    /** A warp's deform levels switched on, at least one: 1 its lattice points, 2 its Bezier anchors and handles over them. */
    var editLevels by mutableStateOf(setOf(2))
        internal set

    /** The mode Tab returns to from Rig mode: the last non-Rig mode the canvas was in or asked for. */
    internal var lastWorkMode = EditHierarchyMode.EDIT

    /**
     * The mode the user asked for that has no part to work on yet, waiting for the pick that gives it
     * one. Null whenever the canvas is in the mode it is showing.
     */
    var deferredMode by mutableStateOf<DeferredMode?>(null)
        internal set

    /** What the status bar says while a request waits: it names the mode, so the click that put it there is not lost. */
    val deferredModePrompt: String?
        get() = deferredMode?.let { deferred ->
            if (deferred.tool in CREATION_TOOLS) tr(deferred.promptKey)
            else tr(deferred.promptKey, modeLabel(deferred.mode))
        }

    fun statusBarMessage( selectedLayerId: String? = state.selectedLayerId, selectedDeformerId: String? = state.selectedDeformerId,) : CanvasStatusMessage = statusBarMessageImpl(selectedLayerId, selectedDeformerId)
    // Painting system state (L1)
    var paintColor by mutableStateOf(androidx.compose.ui.graphics.Color.Black)
    var paintSecondaryColor by mutableStateOf(androidx.compose.ui.graphics.Color.White)
    var paintBrushSize by mutableStateOf(16f)
    var paintPencilSize by mutableStateOf(4f)
    var paintEraserSize by mutableStateOf(24f)
    /** The line width of the shape tool; its own, so drawing a thin outline leaves the brush tip as it was. */
    var paintShapeSize by mutableStateOf(16f)
    var paintBlurSize by mutableStateOf(32f)
    /** The quick selection brush's size; its own, since it is sized to the region being picked rather than to a mark. */
    var paintQuickSelectSize by mutableStateOf(24f)

    /** The open document's longest side in pixels; 0 with nothing open. */
    val documentLongSide: Int
        get() = state.let { it.analysis ?: it.previewModel?.analysis }?.source?.let { maxOf(it.widthPx, it.heightPx) } ?: 0

    /**
     * The largest size any brush takes: never below [MIN_BRUSH_SIZE_LIMIT], and otherwise the document's longest
     * side, since a brush wider than the document has nothing more to cover - counted in the painted layer's own
     * pixels while painting one denser than the canvas.
     */
    val brushSizeLimit: Float
        get() = maxOf(MIN_BRUSH_SIZE_LIMIT, documentLongSide * (if (hierarchyMode == EditHierarchyMode.PAINT) paintPixelsPerShownUnit.coerceAtLeast(1f) else 1f))

    /**
     * How much larger brushes start on this document: 1 up to [io.github.psd2live.core.MeshResolution.REFERENCE_SIDE],
     * in proportion above it, so a default stroke covers the same share of a large document as of a small one.
     */
    val brushScale: Float
        get() = (documentLongSide.toFloat() / io.github.psd2live.core.MeshResolution.REFERENCE_SIDE).coerceAtLeast(1f)

    internal var brushScaleApplied = 1f

    fun fitBrushesToDocument() = fitBrushesToDocumentImpl()
    /** Edge softness of the paint and erase tips: 1 is a pen, 0 fades the whole tip to nothing. */
    var paintHardness by mutableStateOf(0.85f)

    /** The size the active paint tool draws at: pencil, eraser and shapes each keep their own. */
    var paintSize: Float
        get() = when (tool) {
            CanvasTool.PAINT_PENCIL -> paintPencilSize
            CanvasTool.PAINT_ERASER -> paintEraserSize
            CanvasTool.PAINT_SHAPE -> paintShapeSize
            CanvasTool.PAINT_BLUR -> paintBlurSize
            CanvasTool.PAINT_SELECT -> paintQuickSelectSize
            else -> paintBrushSize
        }
        set(value) {
            when (tool) {
                CanvasTool.PAINT_PENCIL -> paintPencilSize = value
                CanvasTool.PAINT_ERASER -> paintEraserSize = value
                CanvasTool.PAINT_SHAPE -> paintShapeSize = value
                CanvasTool.PAINT_BLUR -> paintBlurSize = value
                CanvasTool.PAINT_SELECT -> paintQuickSelectSize = value
                else -> paintBrushSize = value
            }
        }

    /**
     * The painted layer's own pixels per unit of its frame - the unit strokes are handed to the session in. Paint sizes
     * count those pixels, so a brush of 16 px paints 16 of the layer's pixels; 1 with no paint session.
     */
    val paintPixelsPerUnit: Float
        get() = paintSession?.let { sqrt(it.scaleX * it.scaleY) }?.takeIf { it.isFinite() && it > 0f } ?: 1f

    /**
     * Canvas units per unit of the painted layer's frame as the canvas shows it: the scale of the layer's transform,
     * which the tip ring and shape previews are drawn through. 1 with no paint session or an unscaled layer.
     */
    val paintShownScale: Float
        get() = paintSession?.frame?.let { sqrt(abs(it.a * it.d - it.b * it.c)) }?.takeIf { it.isFinite() && it > 0f } ?: 1f

    /** The painted layer's pixels per canvas unit as shown: how large a pixel of it looks against the canvas. */
    val paintPixelsPerShownUnit: Float
        get() = paintPixelsPerUnit / paintShownScale

    /** [paintPixelsPerShownUnit] the paint sizes were last chosen at: 1, the canvas, until a layer is painted. */
    internal var paintSizeDensity = 1f

    /** Whether the active tool stamps the paint tip, which is what the brush keys and HUD act on. */
    val paintBrushActive: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_BRUSH_TOOLS

    /** Whether the selection tool is the quick selection brush, whose ring the canvas shows under the pointer. */
    val paintQuickSelectActive: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool == CanvasTool.PAINT_SELECT && paintSelectShape == PaintSelectShape.QUICK

    fun paintTip() : LayerPaintEngine.Tip = paintTipImpl()
    var paintOpacity by mutableStateOf(1f)
    var paintTolerance by mutableStateOf(32)
    var paintShapeFilled by mutableStateOf(false)

    // Painting assists and the tools after the shape (selection, gradient, blur).
    /** The stroke stabilizer's level, 0 off ([io.github.psd2live.core.PaintStabilizer]). */
    var paintStabilizer by mutableStateOf(0)
    /** Lock transparency: the tools colour only what is already painted, and the eraser paints the background colour. */
    var paintLockAlpha by mutableStateOf(false)
    /** The axes the brush tools mirror their strokes across, through the middle of the canvas. */
    var paintSymmetry by mutableStateOf(io.github.psd2live.core.PaintSymmetry.OFF)
    /** Off makes the bucket and the wand take every pixel of the colour, joined to the click or not. */
    var paintContiguous by mutableStateOf(true)
    /** The selection tool's face; changing it drops a polygon or lasso half drawn with the previous one. */
    var paintSelectShape: PaintSelectShape
        get() = paintSelectShapeState
        set(value) { if (value != paintSelectShapeState) paintSelectDraft = emptyList(); paintSelectShapeState = value }
    internal var paintSelectShapeState by mutableStateOf(PaintSelectShape.RECTANGLE)
    var paintSelectOp by mutableStateOf(io.github.psd2live.core.PaintSelectionOp.REPLACE)
    /** The radius the Feather action softens the selection's edge over, in the layer's pixels. */
    var paintFeather by mutableStateOf(4f)
    /** How far Expand and Contract move the selection's edge, in the layer's pixels. */
    var paintSelectGrow by mutableStateOf(4f)
    var paintGradientRadial by mutableStateOf(false)
    var paintGradientEnd by mutableStateOf(PaintGradientEnd.BACKGROUND)
    /** How far the blur tip moves a pixel towards the blur under it, 0..1. */
    var paintBlurStrength by mutableStateOf(0.5f)
    /** The lasso or polygon outline being drawn, in canvas units; empty when none is. */
    var paintSelectDraft by mutableStateOf<List<Offset>>(emptyList())
        internal set
    /** Where the last brush stroke ended, in canvas units: a Shift + click draws a straight line on from there. */
    internal var paintLastEnd: Offset? = null
    internal var paintStabilizerInHand: io.github.psd2live.core.PaintStabilizer? = null

    /**
     * Whether a fill, gradient, clear or selection change is being worked out off the UI thread: they can cover the
     * whole layer, so they run on [Dispatchers.Default] one after another, and the paint tools, undo and apply wait.
     */
    val paintWorking: Boolean get() = paintPending > 0
    internal var paintPending by mutableStateOf(0)
    internal val paintWork = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    /** The session's background edits; cancelled with the session, a fresh one for the next. */
    internal var paintSessionWork = kotlinx.coroutines.SupervisorJob(paintWork.coroutineContext[kotlinx.coroutines.Job])
    internal var paintJob: kotlinx.coroutines.Job? = null

    /** Which of the shape tool's three faces is in hand. Its keys arm both the shape and the tool. */
    var paintShape by mutableStateOf(PaintShape.LINE)
        internal set

    fun selectPaintShape(shape: PaintShape) = selectPaintShapeImpl(shape)
    fun cyclePaintShape() = cyclePaintShapeImpl()
    fun swapPaintColors() = swapPaintColorsImpl()
    fun resetPaintColors() = resetPaintColorsImpl()
    var isPainting by mutableStateOf(false)
    /** True while the pointer is picking a colour rather than drawing one: the eyedropper's own
     *  gesture, or an Alt + left press over any paint tool. */
    var isSampling by mutableStateOf(false)

    /**
     * True while Alt is held. The pointer reports its modifiers only when it moves, so the key itself
     * latches this - it is what the eyedropper pointer follows, and a pointer that waited for the mouse
     * to twitch would not be there when the artist looks for it. Pointer events then correct it, since a
     * release that lands outside the canvas never reaches the key handler.
     */
    internal var altHeldVersion by mutableIntStateOf(0)
        internal set
    @Volatile internal var altHeldBacking: Boolean = false
    var altHeld: Boolean
        get() = altHeldBacking
        set(value) {
            if (altHeldBacking != value) {
                altHeldBacking = value
                altHeldVersion++
                notifyOverlayDraw()
            }
        }
    var paintStrokeStart by mutableStateOf<Offset?>(null)
    var paintStrokeCurrent by mutableStateOf<Offset?>(null)

    var paintSession by mutableStateOf<PaintSession?>(null)
    /** Where the live paint gesture was last seen: the far end of the segment still to be drawn. */
    internal var lastPaintPoint: Offset? = null

    // Level 2 Bezier Deformer state
    var bezierState by mutableStateOf<BezierDeformerState?>(null)
    /** Persistently selected Level-2 Bezier anchor whose tangent handles stay visible and clickable after release. */
    var selectedBezierAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeBezierAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeBezierHandle by mutableStateOf<Triple<Int, Int, BezierHandleDir>?>(null)
    internal var activeBezierHandleStart: Offset? = null
    @Volatile internal var hoveredBezierAnchorBacking: Pair<Int, Int>? = null
    var hoveredBezierAnchor: Pair<Int, Int>?
        get() { flushPendingHover(); return hoveredBezierAnchorBacking }
        set(value) { if (hoveredBezierAnchorBacking != value) { hoveredBezierAnchorBacking = value; notifyOverlayDraw() } }
    @Volatile internal var hoveredBezierHandleBacking: Triple<Int, Int, BezierHandleDir>? = null
    var hoveredBezierHandle: Triple<Int, Int, BezierHandleDir>?
        get() { flushPendingHover(); return hoveredBezierHandleBacking }
        set(value) { if (hoveredBezierHandleBacking != value) { hoveredBezierHandleBacking = value; notifyOverlayDraw() } }
    /** Hover-corridor anchor kept alive while the pointer travels from an anchor along its handle stems. */
    @Volatile internal var stickyBezierHoverAnchorBacking: Pair<Int, Int>? = null
    var stickyBezierHoverAnchor: Pair<Int, Int>?
        get() { flushPendingHover(); return stickyBezierHoverAnchorBacking }
        set(value) { if (stickyBezierHoverAnchorBacking != value) { stickyBezierHoverAnchorBacking = value; notifyOverlayDraw() } }

    internal fun revealedBezierAnchors() : Set<Pair<Int, Int>> = revealedBezierAnchorsImpl()
    var warpCreateGridRows by mutableStateOf(5)
    var warpCreateGridCols by mutableStateOf(5)
    var warpCreateBezierRows by mutableStateOf(2)
    var warpCreateBezierCols by mutableStateOf(2)
    var warpAddTo by mutableStateOf(WarpAddTo.PARENT_OF_SELECTED)
    var warpSizeStrategy by mutableStateOf(WarpSizeStrategy.SELECTION_BOUNDS)
    /** Explicit part for the next Warp/Rotation; null means inherit from the primary mesh. */
    var warpCreatePartId by mutableStateOf<String?>(null)
    /** Parent deformer id when [warpAddTo] is [WarpAddTo.SPECIFY_PARENT]. */
    var warpSpecifyParentId by mutableStateOf<String?>(null)
    /** Keep the create tool armed after a successful commit (Cubism sequential create). */
    var sequentialCreate by mutableStateOf(false)
    /**
     * Mode to restore when a create session ends. Set when arming a creation tool; cleared on cancel
     * or after a successful create that leaves the session.
     */
    internal var createSessionReturnMode: EditHierarchyMode? = null
    /** Active Blender-style place-then-confirm session; null when not placing. */
    var placement by mutableStateOf<CreatePlacement?>(null)
        internal set
    var placementHandle by mutableStateOf(PlacementHandle.NONE)
        internal set
    /** The box handle a [PlacementHandle.BOX] drag holds. */
    internal var placementBoxHandle = BoundingHandle.NONE
    /** The ghost box handle under the pointer, or the one a drag holds. */
    @Volatile internal var placementHoverBacking: BoundingHandle = BoundingHandle.NONE
    var placementHover: BoundingHandle
        get() { flushPendingHover(); return placementHoverBacking }
        internal set(value) { if (placementHoverBacking != value) { placementHoverBacking = value; notifyOverlayDraw() } }
    internal var placementDragStart: Offset? = null
    internal var placementDragSnapshot: CreatePlacement? = null
    var glueDistance by mutableStateOf(6f)
    /** When true, mesh A and mesh B are swapped relative to selection order. */
    var glueSwapped by mutableStateOf(false)
    var glueSubTool by mutableStateOf(GlueSubTool.BRUSH)
    var glueWeightMode by mutableStateOf(GlueWeightMode.BALANCE)
    var glueStrokeA by mutableStateOf<Set<Int>>(emptySet())
    var glueStrokeB by mutableStateOf<Set<Int>>(emptySet())
    internal var glueStroking = false
    internal var glueErasing = false

    /** The kind of vertex group the weight brush paints; each mesh has one group of each kind. */
    var weightGroupKind by mutableStateOf(VertexGroupKind.PIN)
    /** Unified Weight Binding source kind: simulation group, native Bone, or DeformerChain influence. */
    var weightBindingSourceKind by mutableStateOf(WeightBindingSourceKind.SIMULATION)
    /** Source ID when painting a Bone or DeformerChain influence (null = canvas root for DeformerChain). */
    var weightBindingSourceId by mutableStateOf<String?>(null)
    /** Optional specific DeformInfluence ID being painted. */
    var weightBindingInfluenceId by mutableStateOf<String?>(null)
    /** Blend mode used when creating/painting a DeformInfluence. */
    var weightInfluenceBlendMode by mutableStateOf(InfluenceBlendMode.WEIGHTED_SUM)
    /** Base intensity (0..1) used when creating/painting a DeformInfluence. */
    var weightInfluenceIntensity by mutableStateOf(1f)
    /** Cross-Layer Sync (Seam Sync): paint the exact same spatial weight field across overlapping meshes in one stroke. */
    var weightSyncCrossLayer by mutableStateOf(false)
    /** How strokes and gradients combine with the group; Alt swaps adding and subtracting for one stroke. */
    var weightPaintMode by mutableStateOf(WeightPaintMode.ADD)
    internal var weightStroking = false
    /** The mode the stroke in hand runs in, Alt included; the options bar keeps showing [weightPaintMode]. */
    var weightStrokeMode by mutableStateOf(WeightPaintMode.ADD)
        internal set
    /** Per edited mesh, the strongest reach the current stroke or gradient has at each vertex. */
    var weightStroke by mutableStateOf<Map<String, FloatArray>>(emptyMap())
        internal set
    /** Alt as of the last pointer move, so the brush ring shows a subtracting stroke before it starts. */
    @Volatile internal var weightAltHeldBacking: Boolean = false
    internal var weightAltHeld: Boolean
        get() = weightAltHeldBacking
        set(value) { if (weightAltHeldBacking != value) { weightAltHeldBacking = value; notifyOverlayDraw() } }

    fun weightStrokeModeShown() : WeightPaintMode = weightStrokeModeShownImpl()
    /** The gradient being dragged, in screen space: start and end. */
    var weightGradient by mutableStateOf<Pair<Offset, Offset>?>(null)
        internal set
    var brushSelecting by mutableStateOf(false)

    /**
     * The vertex selection of every edited target, keyed by target id: the drawable id for a mesh, the
     * deformer id for a lattice or a rotation. Edit mode edits all selected meshes at once, so one map
     * holds them all, glued points always whole (see [WeldGroups]). Outside Edit it only ever holds
     * the primary target.
     */
    var selection by mutableStateOf<Map<String, Set<Int>>>(emptyMap())

    var vertices: Set<Int>
        get() = selectionTargetId()?.let { selection[it] }.orEmpty()
        set(value) {
            val id = selectionTargetId()
            val rest = if (hierarchyMode == EditHierarchyMode.EDIT) selection else emptyMap()
            selection = when {
                id == null -> emptyMap()
                value.isEmpty() -> rest - id
                else -> rest + (id to value)
            }
        }
    var radius by mutableStateOf(48f)

    /**
     * Deform's soft selection: a drag or transform of picked points also carries the points around them, each by the
     * [brushFalloff] share of the move its own place would make, out to [softRadius] canvas units from the nearest
     * picked point. It shapes the points of one edit; the committed command is the ordinary geometry it computes.
     */
    var softSelection by mutableStateOf(false)
    var softRadius by mutableStateOf(64f)
    var strength by mutableStateOf(0.5f)
    var hardness by mutableStateOf(0.35f)
    var brushShape by mutableStateOf(BrushShape.CIRCLE)
    var brushAngle by mutableStateOf(0f)
    var brushAspect by mutableStateOf(1f)
    /** How the deform brushes fade from core to rim. */
    var brushFalloff by mutableStateOf(BrushFalloff.SMOOTH)
    /** Independent per-domain brush presets so tuning Deform / Weight / Glue / Subdivide / Mesh Delete stay isolated. */
    internal val brushPresetsByDomain = mutableMapOf<BrushPresetDomain, BrushPresetValues>()
    internal var activeBrushPresetDomain: BrushPresetDomain = BrushPresetDomain.DEFORM

    /** The deform brushes only reach what is joined by edges to the part under the pointer. */
    var connectedOnly by mutableStateOf(false)
    /** Persistent direction toggle for the inflate brush; flipped by the options-bar chip and live Alt. */
    var inflateInvert by mutableStateOf(false)
    /** Operating mode for [CanvasTool.INFLATE]: [InflateMode.PIN] (fixed-point radial) or [InflateMode.BRUSH] (stroke). */
    var inflateMode by mutableStateOf(InflateMode.BRUSH)
    /** Fixed center point of the active [InflateMode.PIN] session in canvas coordinates (y-down), or null if unplanted. */
    var inflatePinCenter by mutableStateOf<Offset?>(null)
        internal set
    /** Radius of the active [InflateMode.PIN] session in canvas pixels; synced with [radius] when planting a new pin. */
    var inflatePinRadius by mutableStateOf(60f)
        internal set
    /** Signed strength of the active [InflateMode.PIN] session in `-1.0f..1.0f` (positive = inflate, negative = deflate). */
    var inflatePinStrength by mutableStateOf(0.35f)
        internal set
    internal var inflatePinDragHandle by mutableStateOf(InflatePinHandle.NONE)
        internal set
    @Volatile internal var hoveredInflatePinHandleBacking: InflatePinHandle = InflatePinHandle.NONE
    internal var hoveredInflatePinHandle: InflatePinHandle
        get() { flushPendingHover(); return hoveredInflatePinHandleBacking }
        set(value) { if (hoveredInflatePinHandleBacking != value) { hoveredInflatePinHandleBacking = value; notifyOverlayDraw() } }
    internal var inflatePinSource: PuppetModel? = null
    internal var inflatePinWorkspaceState: String? = null
    internal var inflatePinTargets: List<CanvasTarget> = emptyList()
    internal var inflatePinPose: Map<String, Float> = emptyMap()
    internal var inflatePinPendingCommands: List<JsonObject> = emptyList()
    internal var inflatePinDragStartPos: Offset = Offset.Zero
    internal var inflatePinDragStartStrength: Float = 0f
    internal var inflatePinDragStartCenter: Offset = Offset.Zero

    val hasActiveInflatePin: Boolean
        get() = inflatePinCenter != null && inflatePinSource != null
    /** Live feedback only: the direction the next stroke would take right now. */
    @Volatile internal var shrinksBacking: Boolean = false
    var shrinks: Boolean
        get() = shrinksBacking
        set(value) { if (shrinksBacking != value) { shrinksBacking = value; notifyOverlayDraw() } }
    /** True while Alt + right-drag is retuning the brush; the overlay keys its HUD and feather fill off it. */
    var adjustingBrush by mutableStateOf(false)
        internal set
    /** Which parameter the live adjustment latched onto; null until the drag clears the lock threshold. */
    var brushAxis by mutableStateOf<BrushAdjustAxis?>(null)
        internal set
    var pathWidth by mutableStateOf(DeformPath.DEFAULT_WIDTH)
    var pathLevel by mutableStateOf(2)
    var pathHardness by mutableStateOf(DeformPath.DEFAULT_HARDNESS)
    var pathClosed by mutableStateOf(false)
    var activePath by mutableStateOf<String?>(null)
    var pathPoint by mutableStateOf(-1)
    /** Path-handle hover index; kept separate from [hoveredVertex] so mesh points are not lit by accident. */
    @Volatile internal var hoveredPathPointBacking: Int? = null
    var hoveredPathPoint: Int?
        get() { flushPendingHover(); return hoveredPathPointBacking }
        set(value) { if (hoveredPathPointBacking != value) { hoveredPathPointBacking = value; notifyOverlayDraw() } }
    /** True only while the current gesture began on a path control point — not while a path point is merely selected. */
    internal var pathDragging = false
    var drawingPath by mutableStateOf(false)
    var draftPathId by mutableStateOf<String?>(null)
    var draft by mutableStateOf(emptyList<Pair<Float, Float>>())
    @Volatile internal var cursorBacking: Offset? = null
    var cursor: Offset?
        get() = cursorBacking
        set(value) {
            if (cursorBacking != value) {
                cursorBacking = value
                notifyOverlayDraw()
            }
        }
    @Volatile internal var marqueeBacking: List<Offset> = emptyList()
    internal var hasMarquee by mutableStateOf(false)
        internal set
    var marquee: List<Offset>
        get() = marqueeBacking
        set(value) {
            if (marqueeBacking != value) {
                marqueeBacking = value
                val nonEmpty = value.isNotEmpty()
                if (hasMarquee != nonEmpty) hasMarquee = nonEmpty
                notifyOverlayDraw()
            }
        }
    @Volatile internal var previewModelState: PuppetModel? = null

    /**
     * What the canvas shows while an edit is pending. Every tool's preview passes through here: the copies over the
     * bangs are made anew from their originals as the preview has them ([SeeThroughLayers.refresh]), as the commit will.
     */
    var preview: PuppetModel?
        get() = previewModelState
        set(value) {
            val next = value?.let { io.github.psd2live.core.SeeThroughLayers.refresh(it, state.previewModel) }
            if (previewModelState !== next) {
                previewModelState = next
                notifyArtDraw()
            }
        }
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var space by mutableStateOf(false)
    var axis by mutableStateOf<String?>(null)
    internal var deformationParameters by mutableStateOf<List<String>>(emptyList())
    var snapDeformationToKeys by mutableStateOf(true)
    var geometryEditStage by mutableStateOf("final")
        internal set
    internal var capturedEditStage: String? = null
    internal var editSourceOwner: RigPreviewModel? = null
    internal var editSourceKey: String? = null
    internal var editSourcePuppet: PuppetModel? = null
    internal var stageSourceOwner: RigPreviewModel? = null
    internal var stageSourceKey: String? = null
    internal var stageSourcePuppet: PuppetModel? = null
    internal val effectiveEditStage get() = if (hierarchyMode == EditHierarchyMode.DEFORM) capturedEditStage ?: geometryEditStage else "auto"
    internal val previewEditStage get() = if (hierarchyMode == EditHierarchyMode.PAINT) "final" else capturedEditStage ?: geometryEditStage
    internal val editSource: PuppetModel?
        get() {
            val current = state.previewModel ?: return null
            val stage = effectiveEditStage
            if (stage == "auto" || stage == "final") return current.rig.puppet
            if (editSourceOwner !== current || editSourceKey != stage) {
                editSourceOwner = current; editSourceKey = stage
                editSourcePuppet = runCatching { GeometryEditStages.resolve(current, stage).puppet }.getOrNull()
            }
            return editSourcePuppet
        }
    /** Static edit-stage puppet (non-live); reflects the stack cursor across Edit/Deform/Select modes. */
    internal val stagePuppet: PuppetModel?
        get() {
            val current = state.previewModel ?: return null
            val stage = previewEditStage
            if (stage == "auto" || stage == "final") return null
            if (stageSourceOwner !== current || stageSourceKey != stage) {
                stageSourceOwner = current; stageSourceKey = stage
                stageSourcePuppet = runCatching { GeometryEditStages.resolve(current, stage).puppet }.getOrNull()
            }
            return stageSourcePuppet
        }
    /** The renderer and tools use the same selected stage, including while no gesture is active. */
    val displayPuppet: PuppetModel? get() { flushPendingDrag(); return gesturePuppet ?: preview ?: stagePuppet }
    fun geometryEditStages() : List<String> = geometryEditStagesImpl()
    fun geometryEditStageLabel(stage: String) : String = geometryEditStageLabelImpl(stage)
    fun geometryEditStageDescription(stage: String) : String = geometryEditStageDescriptionImpl(stage)
    fun changeGeometryEditStage(stage: String) = changeGeometryEditStageImpl(stage)
    var geometryCorrectionMode by mutableStateOf("delta")
    internal var capturedCorrectionMode: String? = null
    var parameter: String?
        get() = deformationParameters.firstOrNull()
        set(value) { deformationParameters = listOfNotNull(value) }

    internal fun selectDeformationParameters(ids: Collection<ParameterId>) = selectDeformationParametersImpl(ids)
    /** The parameters the panel last set, the first of them [parameter]. */
    internal fun deformationParameterIds(): List<String> = deformationParameters

    /**
     * Draws a screen point to the canvas's grid and guides, or null while snapping is off. The viewport sets it;
     * a drag applies it to the grabbed point, not the pointer, so the point itself lands on the line.
     */
    internal var snapScreenPoint: ((Offset) -> Offset)? = null
    /** Where the point a drag grabbed sat on screen at the press, found on the drag's first move. */
    internal var snapAnchor: Offset? = null

    internal fun hoversHandle() : Boolean = hoversHandleImpl()
    internal var activeElementMode by mutableStateOf(0)
    var elementMode: Int
        get() = activeElementMode
        set(value) {
            if (activeElementMode != value) { selectedEdges = emptySet(); selectedFaces = emptySet() }
            activeElementMode = value.coerceIn(0, 2)
        }
    var selectedEdges by mutableStateOf<Set<MeshElement.Edge>>(emptySet())
    var selectedFaces by mutableStateOf<Set<Int>>(emptySet())

    /**
     * The faces the last topology op created, drawn faintly so a provisional patch reads as a patch.
     * Session-only and never persisted: "this is provisional" is a statement about the editing session,
     * not about the document. Dropped by the next commit or cancel, because after either the indices may
     * no longer mean what they meant.
     */
    var topologyFills by mutableStateOf<TopologyFill?>(null)

    /** The knife's anchors, in click order. Empty when no cut is being drawn. */
    var knifeDraft by mutableStateOf<List<MeshRefinementOps.KnifeAnchor>>(emptyList())

    /** The drawable [knifeDraft] belongs to, so switching targets drops a cut that could not apply. */
    internal var knifeDrawableId: String? = null

    /**
     * What the open Warp/Rotation placement, knife cut and path were started on. Their later inputs and confirm
     * are read against this capture, so an edit made elsewhere meanwhile is a conflict, not a reinterpretation.
     */
    internal var placementInput: CanvasInputBuffer<Unit, DrawableSpaceMapping>? = null
    internal var knifeInput: CanvasInputBuffer<MeshRefinementOps.KnifeAnchor, CanvasTarget>? = null
    internal var pathInput: CanvasInputBuffer<Pair<Float, Float>, CanvasTarget>? = null

    /** The only say the artist has over snapping: how close, in screen pixels, counts as "on" a vertex or an
     *  edge. Snapping itself is not optional - outside this radius a click always drops a new point. */
    var knifeSnapRadius by mutableStateOf(10f)

    /** Where the next click would land: the snapped vertex or edge, or the pointer itself. */
    @Volatile internal var knifeHoverBacking: Offset? = null
    var knifeHover: Offset?
        get() { flushPendingHover(); return knifeHoverBacking }
        set(value) { if (knifeHoverBacking != value) { knifeHoverBacking = value; notifyOverlayDraw() } }

    /** "vertex" or "edge" while [knifeHover] sits on a snap target, null while it is a free point. */
    @Volatile internal var knifeSnapKindBacking: String? = null
    var knifeSnapKind: String?
        get() { flushPendingHover(); return knifeSnapKindBacking }
        set(value) { if (knifeSnapKindBacking != value) { knifeSnapKindBacking = value; notifyOverlayDraw() } }

    /** Legacy face accessor synced with [CanvasTool.MESH_POINT] vs [CanvasTool.MESH_KNIFE]. */
    var meshPointMode by mutableStateOf(MeshPointMode.POINT)
        internal set

    fun selectMeshPointMode(mode: MeshPointMode) = selectMeshPointModeImpl(mode)
    /** Whether the dedicated Crease Knife tool is in hand. */
    val knifing: Boolean get() = tool == CanvasTool.MESH_KNIFE

    /** Whether the dedicated Add Vertex & Connect Edge tool is in hand. */
    internal val pointing: Boolean get() = tool == CanvasTool.MESH_POINT

    /** Active chain anchor vertex in [CanvasTool.MESH_POINT]; Esc clears it without leaving the tool. */
    var meshAddChainVertex by mutableStateOf<Int?>(null)
    internal var meshAddChainDrawableId: String? = null
    /** When true, clicking empty canvas / another vertex in [CanvasTool.MESH_POINT] auto-connects from [meshAddChainVertex] as a SOLID edge. */
    var meshAddAutoChain by mutableStateOf(true)
    /** Start vertex while dragging a live SOLID edge from an existing vertex in [CanvasTool.MESH_POINT]. */
    var meshAddDragStartVertex by mutableStateOf<Int?>(null)
        internal set
    @Volatile internal var meshAddDragCurrentBacking: Offset? = null
    var meshAddDragCurrent: Offset?
        get() { flushPendingHover(); return meshAddDragCurrentBacking }
        set(value) { if (meshAddDragCurrentBacking != value) { meshAddDragCurrentBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshAddPreviewBlockedBacking: Boolean = false
    var meshAddPreviewBlocked: Boolean
        get() { flushPendingHover(); return meshAddPreviewBlockedBacking }
        set(value) { if (meshAddPreviewBlockedBacking != value) { meshAddPreviewBlockedBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshAddHoveredEdgeBacking: MeshElement.Edge? = null
    var meshAddHoveredEdge: MeshElement.Edge?
        get() { flushPendingHover(); return meshAddHoveredEdgeBacking }
        set(value) { if (meshAddHoveredEdgeBacking != value) { meshAddHoveredEdgeBacking = value; notifyOverlayDraw() } }
    internal var meshAddPressPos: Offset = Offset.Zero
    internal var meshAddPressShift: Boolean = false
    internal var meshAddPressCtrl: Boolean = false
    internal var meshAddDragMoved: Boolean = false

    /** Dedicated Mesh Delete sub-mode (Click Delete vs Eraser Brush). */
    var meshDeleteSubTool by mutableStateOf(MeshDeleteSubTool.CLICK)
    @Volatile internal var meshDeleteHoveredVertexBacking: Int? = null
    var meshDeleteHoveredVertex: Int?
        get() { flushPendingHover(); return meshDeleteHoveredVertexBacking }
        set(value) { if (meshDeleteHoveredVertexBacking != value) { meshDeleteHoveredVertexBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshDeleteHoveredEdgeBacking: MeshElement.Edge? = null
    var meshDeleteHoveredEdge: MeshElement.Edge?
        get() { flushPendingHover(); return meshDeleteHoveredEdgeBacking }
        set(value) { if (meshDeleteHoveredEdgeBacking != value) { meshDeleteHoveredEdgeBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshDeleteHoveredEdgeRoleBacking: MeshEdgeRole? = null
    var meshDeleteHoveredEdgeRole: MeshEdgeRole?
        get() { flushPendingHover(); return meshDeleteHoveredEdgeRoleBacking }
        set(value) { if (meshDeleteHoveredEdgeRoleBacking != value) { meshDeleteHoveredEdgeRoleBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshEraserVerticesBacking: Set<Int> = emptySet()
    var meshEraserVertices: Set<Int>
        get() { flushPendingHover(); return meshEraserVerticesBacking }
        set(value) { if (meshEraserVerticesBacking != value) { meshEraserVerticesBacking = value; notifyOverlayDraw() } }
    @Volatile internal var meshEraserEdgesBacking: Set<MeshElement.Edge> = emptySet()
    var meshEraserEdges: Set<MeshElement.Edge>
        get() { flushPendingHover(); return meshEraserEdgesBacking }
        set(value) { if (meshEraserEdgesBacking != value) { meshEraserEdgesBacking = value; notifyOverlayDraw() } }
    internal var meshErasing = false
    internal var meshDeleteClickPending = false
    internal var meshDeletePressPos: Offset = Offset.Zero
    internal var meshDeletePressVertex: Int? = null
    internal var meshDeletePressEdge: MeshElement.Edge? = null

    fun undoDraftPoint() = undoDraftPointImpl()
    /** PS-pen-style ArtMesh Bezier split session (active when using [CanvasTool.ARTMESH_SPLIT]). */
    var splitSession by mutableStateOf<ArtMeshSplitSession?>(null)
    internal var splitDragState by mutableStateOf<SplitPenDrag?>(null)
    @Volatile internal var splitHoverScreenBacking: Offset? = null
    internal var splitHoverScreen: Offset?
        get() { flushPendingHover(); return splitHoverScreenBacking }
        set(value) { if (splitHoverScreenBacking != value) { splitHoverScreenBacking = value; notifyOverlayDraw() } }
    @Volatile internal var splitHoverTargetBacking: SplitPenHit? = null
    internal var splitHoverTarget: SplitPenHit?
        get() { flushPendingHover(); return splitHoverTargetBacking }
        set(value) { if (splitHoverTargetBacking != value) { splitHoverTargetBacking = value; notifyOverlayDraw() } }
    internal var splitLastAltHeld = false

    /** Canvas pixels between the vertices one point-tool stroke lays; a click lays one. */
    var pointSpacing by mutableStateOf(24f)

    /** Whether the point tool repeats each add, vertex delete and edge delete at its mirror image across the mesh's vertical centre. */
    var pointMirror by mutableStateOf(false)

    /** The vertices the subdivide brush is currently covering; the stroke's union, not the last radius. */
    @Volatile internal var subdivideEdgesBacking: Set<MeshElement.Edge> = emptySet()
    var subdivideEdges: Set<MeshElement.Edge>
        get() { flushPendingHover(); return subdivideEdgesBacking }
        set(value) { if (subdivideEdgesBacking != value) { subdivideEdgesBacking = value; notifyOverlayDraw() } }
    internal var subdividing = false
    /** True when operating on whole selected objects rather than a vertex subset. */
    val objectMode get() = isRigMode && focusLevel == CanvasFocusLevel.OBJECT
    var objects: Set<String>
        get() = state.selectedLayerIds.ifEmpty { setOfNotNull(state.selectedLayerId) }
        set(value) {
            val ordered = LinkedHashSet(value)
            if (objects == ordered && state.selectedReferenceId == null && (ordered.isEmpty() || state.selectedDeformerId == null)) return
            glueSwapped = false
            viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) { current ->
                current.copy(
                    selectedReferenceId = null,
                    selectedLayerIds = ordered,
                    selectedLayerId = current.selectedLayerId?.takeIf { it in ordered } ?: ordered.lastOrNull(),
                    selectedDeformerId = if (ordered.isNotEmpty()) null else current.selectedDeformerId,
                )
            }
            if (ordered.isEmpty()) ensureValidElementFocus()
        }
    var selectionStyle by mutableStateOf(SelectionStyle.BOX)

    // Visual feedback & hover state (non-snapshot: read directly by CompositedCanvas overlay & cursor resolver)
    @Volatile internal var hoveredVertexBacking: Int? = null
    var hoveredVertex: Int?
        get() { flushPendingHover(); return hoveredVertexBacking }
        set(value) { if (hoveredVertexBacking != value) { hoveredVertexBacking = value; notifyOverlayDraw() } }
    @Volatile internal var hoveredHandleBacking: BoundingHandle = BoundingHandle.NONE
    var hoveredHandle: BoundingHandle
        get() { flushPendingHover(); return hoveredHandleBacking }
        set(value) { if (hoveredHandleBacking != value) { hoveredHandleBacking = value; notifyOverlayDraw() } }
    @Volatile internal var hoveredCageHandleBacking: CageHandle = CageHandle.None
    var hoveredCageHandle: CageHandle
        get() { flushPendingHover(); return hoveredCageHandleBacking }
        set(value) { if (hoveredCageHandleBacking != value) { hoveredCageHandleBacking = value; notifyOverlayDraw() } }
    @Volatile internal var stickyCageAnchorBacking: Pair<Int, Int>? = null
    var selectedCageAnchor by mutableStateOf<Pair<Int, Int>?>(null)
    var activeCageHandle: CageHandle = CageHandle.None
        internal set
    @Volatile internal var isHoveringObjectBacking: Boolean = false
    var isHoveringObject: Boolean
        get() { flushPendingHover(); return isHoveringObjectBacking }
        set(value) { isHoveringObjectBacking = value }
    /** What object mode would pick at the pointer right now; drives the colour annotation and its HUD. */
    @Volatile internal var hoveredPickBacking: HierarchyPick? = null
    var hoveredPick: HierarchyPick?
        get() { flushPendingHover(); return hoveredPickBacking }
        set(value) { if (hoveredPickBacking != value) { hoveredPickBacking = value; notifyOverlayDraw() } }
    var activeHandle by mutableStateOf(BoundingHandle.NONE)
    var dragStartPos by mutableStateOf(Offset.Zero)
    var initialBounds by mutableStateOf<BoundingBox?>(null)
    /** True while the live gesture is a box drag, as opposed to a pick, a marquee or a brush stroke. */
    internal var boxDrag = false
    /**
     * The points each target's box drag moves, frozen at press. Index-aligned with [objectTargets]: the
     * whole geometry for the object tools and for a rotation deformer, the vertex selection otherwise.
     */
    internal var dragIndices = emptyList<Set<Int>>()
    /** The box a drag is currently showing, in frame coordinates. Null except while a gesture is live. */
    @Volatile internal var currentDragBoundsBacking: BoundingBox? = null
    var currentDragBounds: BoundingBox?
        get() = currentDragBoundsBacking
        set(value) {
            if (currentDragBoundsBacking != value) {
                currentDragBoundsBacking = value
                notifyOverlayDraw()
            }
        }

    /**
     * The transform frame's orientation in degrees. The box is a rectangle *inside* this frame rather
     * than a fresh axis-aligned hull of the selection — which is what lets rotate, then move, then scale
     * read as one continuous Photoshop-style transform instead of three that each reset the box.
     *
     * Its lifetime is the tool session: switching tools (which cancels) or Escape resets it to
     * axis-aligned. Picking another object, and a gesture committing, do not.
     */
    @Volatile internal var frameAngleBacking: Float = 0f
    var frameAngle: Float
        get() = frameAngleBacking
        internal set(value) {
            if (frameAngleBacking != value) {
                frameAngleBacking = value
                notifyOverlayDraw()
            }
        }

    /** The frame orientation and pivot frozen at press, so a drag is measured against one frame. */
    internal var frameAngleAtPress = 0f
    internal var framePivotAtPress = Offset.Zero

    /**
     * The anchor the box turns about and an Alt scale grows from, as a point of the box ([TransformFrame.anchorUv]),
     * with the selection it was placed on. Null, or another selection, leaves it on the pivot. Like [frameAngle] it
     * lasts for the tool session; being a point of the box, it rides along through every gesture.
     */
    internal var transformAnchor by mutableStateOf<Pair<Any, Offset>?>(null)
    /** The anchor as a point of the box at press, and where it was on the screen, so a drag's box carries it along. */
    internal var anchorUvAtPress = Offset(0.5f, 0.5f)
    internal var frameAnchorAtPress = Offset.Zero
    /** True while the live gesture drags the anchor. */
    internal var anchorDragging = false

    /**
     * The layer SELECT picked on press. A marquee started on top of an object is still a marquee, so a
     * release that catches nothing has to fall back to this rather than replace the pick with the empty
     * set — a plain click jitters a few raw pixels, which is enough to count as a drag.
     */
    internal var pressedObject: String? = null
    internal var objectMarquee = false
    internal var pendingEditObjectPick: PendingEditObjectPick? = null
    /**
     * Deferred ArtMesh pick for brush tools (deform / weight brushes): a quick short-click on another
     * ArtMesh switches target in-place (matching Select), while holding longer than [BRUSH_CLICK_MAX_MS]
     * or dragging past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX] stays on the current target(s) and sculpts.
     */
    internal var pendingBrushObjectPick: PendingEditObjectPick? = null
    internal var pendingBrushUsesEditMeshes = false
    internal var gestureClockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    internal var initialScreenPoints = emptyList<List<Offset>>()

    /** Per target of a box drag, how far each point follows the picked ones under soft selection; null without it. */
    internal var softWeightsAtPress = emptyList<FloatArray?>()
    internal var objectTargets = emptyList<CanvasTarget>()
    internal var pendingObjectsBacking: List<JsonObject> = emptyList()
    internal var pendingObjectsSupplier: (() -> List<JsonObject>)? = null
    internal var pendingObjects: List<JsonObject>
        get() = pendingObjectsSupplier?.invoke()?.also { pendingObjectsBacking = it; pendingObjectsSupplier = null } ?: pendingObjectsBacking
        set(value) { pendingObjectsBacking = value; pendingObjectsSupplier = null }
    /** The rectangle an object-mode box drag moves a file-imported layer to, when the drag only moves and scales it. */
    internal var start = Offset.Zero
    internal var previous = Offset.Zero
    internal var targetAtPress: CanvasTarget? = null
    internal var original: PuppetModel? = null

    internal var pendingBacking: JsonObject? = null
    internal var pendingSupplier: (() -> JsonObject)? = null
    internal var pending: JsonObject?
        get() = pendingBacking ?: pendingSupplier?.invoke()?.also { pendingBacking = it; pendingSupplier = null }
        set(value) { pendingBacking = value; pendingSupplier = null }
    /** Shared by geometry editing tools; retained until the document transaction commits or cancels. */
    internal var capturedEditPose: Map<ParameterId, Float>? by mutableStateOf<Map<ParameterId, Float>?>(null)
        internal set
    internal var gestureState: String? = null
        set(value) {
            field = value
            if (value == null) { capturedEditPose = null; capturedCorrectionMode = null; capturedEditStage = null }
        }
    internal var moved = false
    internal var additive = false
    internal var subtractive = false
    /** Inflate direction is latched here on press so a stroke never flips sign mid-drag. */
    internal var shrinkAtPress = false
    /** Alt + right-drag latches its anchor and the pre-drag brush values here, so Alt can be released mid-drag. */
    internal var brushAnchor = Offset.Zero
    internal var brushRadiusAtStart = 48f
    internal var brushHardnessAtStart = 0.35f
    internal var brushAngleAtStart = 0f
    internal var paintSizeAtStart = 16f
    internal var paintHardnessAtStart = 0.85f
    internal var paintOpacityAtStart = 1f
    /** Which colour a live pick is filling in, latched at the press so Alt can be let go mid-scrub. */
    internal var samplingSecondary = false
    /** When the painted bitmap was last republished, in [System.nanoTime] units. */
    internal var lastPaintBitmapAt = 0L
    /** State, so chrome that lasts only as long as the gesture (the drag guide) leaves on the release itself. */
    internal var draggingState by mutableStateOf(false)
    internal var dragging: Boolean
        get() = draggingState
        set(value) {
            if (value && !draggingState && hierarchyMode == EditHierarchyMode.DEFORM && !posing() && capturedEditPose == null) {
                capturedEditPose = pose.mapKeys { ParameterId(it.key) }.toMap()
                capturedCorrectionMode = geometryCorrectionMode
                capturedEditStage = geometryEditStage
            }
            draggingState = value
        }
    internal var ctrlAtPress = false

    /** Active brush deformation vertex weights [0f..1f] for target points; non-null while a brush stroke is live. */
    @Volatile internal var activeBrushWeightsBacking: FloatArray? = null
    var activeBrushWeights: FloatArray?
        get() = activeBrushWeightsBacking
        set(value) { if (activeBrushWeightsBacking !== value) { activeBrushWeightsBacking = value; notifyOverlayDraw() } }
    /** Screen position where the active brush stroke was pressed. */
    @Volatile internal var activeBrushCenterBacking: Offset? = null
    var activeBrushCenter: Offset?
        get() = activeBrushCenterBacking
        set(value) { if (activeBrushCenterBacking != value) { activeBrushCenterBacking = value; notifyOverlayDraw() } }

    fun cycleBrushShape() = cycleBrushShapeImpl()
    /**
     * The last two puppets' [TargetCache]s. A drag asks for targets of both its preview and the document's puppet in
     * every frame (tool options, keyform targets): with one slot each call threw the other's worlds and geometry away.
     */
    internal val targetCaches = ArrayDeque<TargetCache>(2)

    val inGesture get() = dragging
    val model get() = preview ?: requireNotNull(editSource)
    val pose get() = viewModel.canvasPose(state).mapKeys { it.key.raw }

    /** Whether the Select tool renders and hit-tests the interactive TransformBox (Photoshop "Show Transform Controls"). */
    var showTransformControls by mutableStateOf(true)

    /** Unified Arrow tool (and legacy TRANSFORM alias) owns the TransformBox whenever enabled and objects or >=2 vertices are selected. */
    val drawsTransformBox get() =
        showTransformControls &&
            (tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM) &&
            (hierarchyMode == EditHierarchyMode.DEFORM || hierarchyMode == EditHierarchyMode.SELECT || hierarchyMode == EditHierarchyMode.EDIT) &&
            selectionHasExtent

    /**
     * Whether the selection spans enough to be scaled or turned, which is what both the transform box and
     * the numeric scale / rotate rows need.
     *
     * A rotation deformer always does — it turns about its origin, which is an axis point rather than the
     * selection's own centre. A point selection needs two points that are not on the same spot: one point
     * has no extent of its own, so the only thing it can do is move. The box agrees by construction —
     * `frameOf` answers null for the same selection, which is what keeps the handles off a lone point.
     */
    internal var cachedExtentModel: PuppetModel? = null
    internal var cachedExtentObjectMode: Boolean = false
    internal var cachedExtentHierarchyMode: EditHierarchyMode? = null
    internal var cachedExtentSelectedLayerId: String? = null
    internal var cachedExtentSelectedDeformerId: String? = null
    internal var cachedExtentObjects: Set<String>? = null
    internal var cachedExtentSelection: Map<String, Set<Int>>? = null
    internal var cachedExtentVertices: Set<Int>? = null
    internal var cachedExtentFocusLevel: CanvasFocusLevel? = null
    internal var cachedExtentElementMode: Int = -1
    internal var cachedExtentWeightSync: Boolean = false
    internal var cachedExtentValue: Boolean = false

    val selectionHasExtent: Boolean
        get() {
            val activeModel = preview ?: editSource ?: return false
            val curState = state
            val curObjMode = objectMode
            val curHMode = hierarchyMode
            val curLayerId = curState.selectedLayerId
            val curDefId = curState.selectedDeformerId
            val curObjects = objects
            val curSelection = selection
            val curVertices = vertices
            val curFocus = focusLevel
            val curElemMode = elementMode
            val curWeightSync = weightSyncCrossLayer
            if (cachedExtentModel === activeModel &&
                cachedExtentObjectMode == curObjMode &&
                cachedExtentHierarchyMode == curHMode &&
                cachedExtentSelectedLayerId == curLayerId &&
                cachedExtentSelectedDeformerId == curDefId &&
                cachedExtentObjects === curObjects &&
                cachedExtentSelection === curSelection &&
                cachedExtentVertices === curVertices &&
                cachedExtentFocusLevel == curFocus &&
                cachedExtentElementMode == curElemMode &&
                cachedExtentWeightSync == curWeightSync
            ) {
                return cachedExtentValue
            }
            val result = computeSelectionHasExtent(activeModel, curObjMode, curHMode)
            cachedExtentModel = activeModel
            cachedExtentObjectMode = curObjMode
            cachedExtentHierarchyMode = curHMode
            cachedExtentSelectedLayerId = curLayerId
            cachedExtentSelectedDeformerId = curDefId
            cachedExtentObjects = curObjects
            cachedExtentSelection = curSelection
            cachedExtentVertices = curVertices
            cachedExtentFocusLevel = curFocus
            cachedExtentElementMode = curElemMode
            cachedExtentWeightSync = curWeightSync
            cachedExtentValue = result
            return result
        }

    /**
     * Whether the shared Precise Transform controls have something to act on.
     */
    val hasTransformSelection: Boolean
        get() {
            if (objectMode) return transformTargets(model).isNotEmpty()
            if (hierarchyMode !in setOf(EditHierarchyMode.DEFORM, EditHierarchyMode.EDIT)) return false
            if (editsMeshes()) return selection.values.any { it.isNotEmpty() }
            val t = target() ?: return false
            return t.kind == "rotation" || vertices.any { it in 0 until t.count }
        }
    val editable get() = editSource != null && !busy && !state.workspaceEditBusy && !state.isGenerating && !state.isAnalyzing && state.historySnapshot != null

    fun selectionTarget( layerId: String? = state.selectedLayerId, deformerId: String? = state.selectedDeformerId,) : CanvasTarget? = selectionTargetImpl(layerId, deformerId)
    fun target(source: PuppetModel? = preview ?: editSource, layerId: String? = state.selectedLayerId, deformerId: String? = state.selectedDeformerId) : CanvasTarget? = targetImpl(source, layerId, deformerId)
    fun screen(local: FloatArray, target: CanvasTarget, viewport: CanvasViewport) : List<Offset> = screenImpl(local, target, viewport)
    fun rotationGuideScreen(t: CanvasTarget, viewport: CanvasViewport) : List<Offset> = rotationGuideScreenImpl(t, viewport)
    fun local(point: Offset, target: CanvasTarget, viewport: CanvasViewport, seed: Pair<Float, Float> = 0.5f to 0.5f) : Pair<Float, Float> = localImpl(point, target, viewport, seed)
    fun paths() = model.deformPaths.filter { it.drawableId.raw == target()?.id && it.editLevel == pathLevel }
    fun selectedPath() = paths().firstOrNull { it.id == activePath }

    fun reconcileWithDocument() = reconcileWithDocumentImpl()
    fun targetLayerId(t: CanvasTarget? = target(deformerId = null)) : String? = targetLayerIdImpl(t)
    fun paintTarget(pos: Offset? = null, viewport: CanvasViewport? = null) : CanvasTarget? = paintTargetImpl(pos, viewport)
    fun startPaintSession(layerId: String? = null, forceReload: Boolean = false) : PaintSession? = startPaintSessionImpl(layerId, forceReload)
    fun ensurePaintSession(layerId: String? = null): PaintSession? =
        startPaintSession(layerId, forceReload = false)

    fun canUndoPaint(layerId: String? = targetLayerId(paintTarget())): Boolean =
        paintSession?.canUndo() == true

    fun canRedoPaint(layerId: String? = targetLayerId(paintTarget())): Boolean =
        paintSession?.canRedo() == true

    fun undoPaint(layerId: String = targetLayerId(paintTarget()) ?: "") = undoPaintImpl(layerId)
    fun redoPaint(layerId: String = targetLayerId(paintTarget()) ?: "") = redoPaintImpl(layerId)
    fun jumpToPaintStroke(index: Int) = jumpToPaintStrokeImpl(index)
    fun resetPaintSession() = resetPaintSessionImpl()
    fun discardPaintSession() = discardPaintSessionImpl()
    fun closePaintSession() = closePaintSessionImpl()
    fun finishPaintSession(onCommitted: (() -> Unit)? = null) = finishPaintSessionImpl(onCommitted)
    fun clearCurrentLayerPaint() = clearCurrentLayerPaintImpl()
    fun samplePaintDominantColor() : Int? = samplePaintDominantColorImpl()
    fun applyContourFillStroke(options: io.github.psd2live.core.MeshFillStrokeOptions, expectedSession: PaintSession? = null) = applyContourFillStrokeImpl(options, expectedSession)
    fun openContourFillStrokeDialog() = openContourFillStrokeDialogImpl()
    val canRebuildPaintMesh: Boolean
        get() {
            val session = paintSession ?: return false
            val preview = state.previewModel ?: return false
            if (session.paintsMaterial) return false
            val layer = preview.analysis.source.layers.singleOrNull { it.id.raw == session.layerId } ?: return false
            return !DepthSplit.isFrontLayer(preview, layer.id.raw)
        }

    fun commitPaintSession(rebuildMesh: Boolean = false) = commitPaintSessionImpl(rebuildMesh)
    fun sampleColorAt(pos: Offset, viewport: CanvasViewport) : androidx.compose.ui.graphics.Color? = sampleColorAtImpl(pos, viewport)
    /**
     * Whether the pointer is the eyedropper right now, Photoshop's way: the eyedropper tool always is,
     * and Alt turns any paint tool into one for as long as it is held - so the pointer shows the pipette
     * and a left click takes a colour without leaving the brush. A stroke already under way stays a
     * stroke, and Alt + right-drag is the tip being retuned, which shows the tip instead.
     */
    val eyedropperArmed: Boolean
        get() = hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_TOOLS && !adjustingBrush &&
            (tool == CanvasTool.PAINT_EYEDROPPER || isSampling || (altHeld && !dragging && tool != CanvasTool.PAINT_SELECT))

    fun pickCursor() : Offset? = pickCursorImpl()
    internal var paintSelectOpInHand = io.github.psd2live.core.PaintSelectionOp.REPLACE

    fun selectAllPaint() = paintSelect("all")
    fun deselectPaint() = paintSelect("none")
    fun invertPaintSelection() { if (paintHasSelection) paintSelect("invert") }
    fun featherPaintSelection() = paintSelect("feather") { put("radius", (paintFeather / paintPixelsPerUnit).coerceIn(0.5f, 256f)) }
    fun growPaintSelection(contract: Boolean = false) = growPaintSelectionImpl(contract)
    /** Selects the layer's pixels by their opacity, Photoshop's Ctrl + click on the thumbnail. */
    fun selectOpaquePaint(op: io.github.psd2live.core.PaintSelectionOp = io.github.psd2live.core.PaintSelectionOp.REPLACE) =
        paintSelect("opaque", op)
    val paintHasSelection: Boolean get() = paintSession?.hasSelection == true

    fun fillPaintSelection(secondary: Boolean = false) = fillPaintSelectionImpl(secondary)
    fun deletePaintSelection() = deletePaintSelectionImpl()
    fun deleteInPaint() = deleteInPaintImpl()
    fun paintShortcut(action: ShortcutAction) : Boolean = paintShortcutImpl(action)
    /** The quick selection stroke in hand, in canvas units; empty when none is. */
    internal var paintQuickStroke: MutableList<Offset> = mutableListOf()
    /** How many points of [paintQuickStroke] have been sent to the session; the next piece starts at the last of them. */
    internal var paintQuickLanded = 0

    fun finishPaintPolygon() : Boolean = finishPaintPolygonImpl()
    /** A free transform in hand: the box over the lifted pixels, where they sat on the raster, and how they look. */
    internal class PaintTransformInHand(val box: PaintTransformBox, val region: java.awt.Rectangle,
        val preview: androidx.compose.ui.graphics.ImageBitmap)

    /** The free transform in hand, or null; its pixels are off the raster ([PaintSession.lift]) meanwhile. */
    var paintTransform by mutableStateOf<PaintTransformInHand?>(null)
        internal set
    /** Smooth (bilinear) resampling for a transform; off keeps hard pixels, for pixel art. */
    var paintTransformSmooth by mutableStateOf(true)
    /** Whether a lift is being worked out: the box arrives when it has. */
    internal var paintTransformLifting by mutableStateOf(false)
    /** Bumped whenever a transform is dropped, so a lift arriving after is put back rather than shown. */
    internal var paintTransformSerial = 0
    internal var paintTransformHandle: PaintTransformBox.Handle? = null
    internal var paintTransformStart = io.github.psd2live.document.LayerTransform.IDENTITY
    internal var paintTransformFrom = Offset.Zero

    /** Whether a free transform is in hand or on its way: the other paint commands wait for it to be applied or cancelled. */
    val paintTransformInFlight: Boolean get() = paintTransform != null || paintTransformLifting

    fun applyPaintTransform(then: () -> Unit = {}) = applyPaintTransformImpl(then)
    fun cancelPaintTransform(now: Boolean = false) = cancelPaintTransformImpl(now)
    fun cancel() = cancelImpl()
    fun resetSelection() = resetSelectionImpl()
    fun activateTool(next: CanvasTool) = activateToolImpl(next)
    fun beginTreeCreate( kind: CreatePlacementKind, relation: CreateRelation, anchorIsDeformer: Boolean, anchorId: String,) = beginTreeCreateImpl(kind, relation, anchorIsDeformer, anchorId)
    fun selectImportedLayer(layerId: String) = selectImportedLayerImpl(layerId)
    fun updatePlacementName(name: String) { placement = placement?.copy(name = name) }
    fun updatePlacementPart(partId: String?) { placement = placement?.copy(partId = partId) }
    fun updatePlacementGrid(rows: Int, cols: Int) = updatePlacementGridImpl(rows, cols)
    fun updatePlacementBezier(rows: Int, cols: Int) = updatePlacementBezierImpl(rows, cols)
    fun updatePlacementRotationDirection(deg: Float) = updatePlacementRotationDirectionImpl(deg)
    fun cancelPlacement() = clearPlacementUi()

    fun confirmPlacement() = confirmPlacementImpl()
    fun placementScreenRect(viewport: CanvasViewport) : Rect? = placementScreenRectImpl(viewport)
    fun placementPivotScreen(viewport: CanvasViewport) : Pair<Offset, Offset>? = placementPivotScreenImpl(viewport)
    /** The Warp ghost as a transform box: upright, centred on its rectangle, with its anchor. */
    fun placementFrame(viewport: CanvasViewport): TransformFrame? = placement?.let { placementFrameOf(it, viewport) }

    @JvmName("changeHierarchyMode")
    fun setHierarchyMode(next: EditHierarchyMode) = setHierarchyModeImpl(next)
    internal var temporarySelection: TemporarySelection? = null
    internal val temporarilySelecting get() = temporarySelection != null

    internal fun beginTemporarySelection() : Boolean = beginTemporarySelectionImpl()
    internal fun endTemporarySelection() = endTemporarySelectionImpl()
    internal fun toggleQuickPreview() = toggleQuickPreviewImpl()
    fun resolveDeferredMode() = resolveDeferredModeImpl()
    fun deformLevelsShown() : Boolean = deformLevelsShownImpl()
    /** Switches to [level] alone, as the number keys do. */
    fun setEditLevel(level: Int) = switchEditLevels(setOf(level))

    /** Switches [level] on or off beside the other, as its button does; the last one on stays on. */
    fun toggleEditLevel(level: Int) = switchEditLevels(if (level in editLevels) editLevels - level else editLevels + level)

    val warpBezierDivisions: Map<String, Pair<Int, Int>> get() = SceneBezierEdits.divisionsMap(model)
    internal var bezierTargetId: String? = null
    internal var bezierSourcePoints: FloatArray? = null
    internal var bezierResidual = FloatArray(0)

    fun setBezierDivisionsLive(token: String, rows: Int, columns: Int) = setBezierDivisionsLiveImpl(token, rows, columns)
    fun ensureBezierState() = ensureBezierStateImpl()
    fun resetBezierControlPoints() = resetBezierControlPointsImpl()
    fun clearHover() = clearHoverImpl()
    fun transformReadout(viewport: CanvasViewport) : String? = transformReadoutImpl(viewport)
    fun transformFrame(viewport: CanvasViewport) : TransformFrame? = transformFrameImpl(viewport)
    internal var cachedGeometrySource: PuppetModel? = null
    internal var cachedGeometryPose = emptyMap<ParameterId, Float>()
    internal var cachedGeometry: RigDeformedGeometry? = null

    /** Bounds of [cachedGeometry]'s drawables; the hover asks for them on every pointer move. */
    internal var cachedBoundsGeometry: RigDeformedGeometry? = null
    internal var cachedBounds = emptyMap<String, Bounds>()

    internal var cachedCornersPoints: Map<String, FloatArray>? = null
    internal var cachedCornersViewport: CanvasViewport? = null
    internal var cachedCorners = emptyMap<String, java.awt.geom.Area>()

    internal var cachedPickableCornersPoints: Map<String, FloatArray>? = null
    internal var cachedPickableCornersViewport: CanvasViewport? = null
    internal var cachedPickableCorners = emptyMap<String, java.awt.geom.Area>()

    internal var warpOutlineSource: PuppetModel? = null
    internal var warpOutlinePose = emptyMap<ParameterId, Float>()
    internal var warpOutlineIds = emptySet<String>()
    internal var warpOutlinePoints = emptyMap<String, FloatArray>()

    /** The rig the canvas is drawing right now: the gesture's preview when one is live, else the rig. */
    internal val drawnPreview: RigPreviewModel?
        get() = state.previewModel?.let { source -> displayPuppet?.let { source.copy(rig = source.rig.copy(puppet = it)) } ?: source }

    internal fun evaluatedGeometry() : RigDeformedGeometry? = evaluatedGeometryImpl()
    internal fun layerCandidates(pos: Offset, viewport: CanvasViewport) : List<String> = layerCandidatesImpl(pos, viewport)
    fun deformerCorners(viewport: CanvasViewport) : Map<String, java.awt.geom.Area> = deformerCornersImpl(viewport)
    fun activeWarpIds(canvasState: PSD2LiveState = state) : Set<String> = activeWarpIdsImpl(canvasState)
    fun activeRotationIds(canvasState: PSD2LiveState = state) : Set<String> = activeRotationIdsImpl(canvasState)
    internal var cachedPickableWarpsSource: PuppetModel? = null
    internal var cachedPickableWarpsVisibility: Map<String, Boolean>? = null
    internal var cachedPickableWarps: Set<String> = emptySet()
    internal var cachedPickableRotationsSource: PuppetModel? = null
    internal var cachedPickableRotationsVisibility: Map<String, Boolean>? = null
    internal var cachedPickableRotations: Set<String> = emptySet()
    internal var cachedHitNeedlesSource: PuppetModel? = null
    internal var cachedHitNeedlesPose: Map<ParameterId, Float>? = null
    internal var cachedHitNeedlesViewport: CanvasViewport? = null
    internal var cachedHitNeedlesIds: Set<String> = emptySet()
    internal var cachedHitNeedles: List<RigInformationOverlay.RotationNeedle> = emptyList()

    fun updateHover(pos: Offset, viewport: CanvasViewport, ctrl: Boolean = false, shift: Boolean = false) = updateHoverImpl(pos, viewport, ctrl, shift)
    fun activeCursor() : java.awt.Cursor = activeCursorImpl()
    fun commit(command: JsonObject) = commitImpl(command)
    internal var pendingLayers: LayerMove? = null
    internal var pendingLayerArgs: PendingLayerMoveArgs? = null

    /** A keyform mirror the deform menu can run (see [KeyformMirror]). */
    enum class KeyformMirrorAction {
        /** The key in hand reflected onto the opposite key: a head turned one way made from the other. */
        TO_OPPOSITE_KEY,
        /** The opposite key reflected onto the key in hand. */
        FROM_OPPOSITE_KEY,
        /** The key in hand reflected onto the opposite-side object at its mirrored key: the right eye from the left. */
        TO_OPPOSITE_OBJECT,
        /** The key in hand flipped left to right about the object's own center. */
        IN_PLACE,
        /** Every key on the side the pose is on reflected onto the other side. */
        ALL_KEYS,
        /** Every key reflected onto the opposite-side object. */
        ALL_KEYS_TO_OBJECT,
    }

    /** The mirror commands of one action, what its label names, and the pose that shows what it writes (null stays). */
    internal class KeyformMirrorPlan(val commands: List<JsonObject>, val label: String, val shows: Map<String, Float>?)

    internal fun keyformMirrorPlan(action: KeyformMirrorAction) : KeyformMirrorPlan? = keyformMirrorPlanImpl(action)
    fun mirrorKeyform(action: KeyformMirrorAction) = mirrorKeyformImpl(action)
    /**
     * A keyform copied in Deform: what it was copied from, taken when copied ([KeyformTools.Snapshot] - so a paste
     * writes what was copied, however the source changes after), the key it was copied at and what the paste rows
     * name it.
     */
    internal class KeyformClip(
        val snapshot: KeyformTools.Snapshot,
        val key: Map<String, Float>,
        val label: String,
        val fromCrossProject: Boolean = false,
    ) {
        val kind: String get() = snapshot.kind
        val id: String get() = snapshot.id
    }

    /** What a paste writes: one clip per object copied together. */
    var keyformClipboard by mutableStateOf<List<KeyformClip>>(emptyList())
    internal var lastSyncedKeyformClipId: String? = null

    /** A keyform tool the deform menu runs on the keys in hand (see [KeyformTools]). */
    enum class KeyformToolAction { RESET_DEFAULT, RESET_REST, INTERPOLATE, PASTE, RESTORE }

    /** How a paste writes: what it carries, how far it moves the key toward the copied values, and a flip. */
    internal data class KeyformPasteOptions(
        val channels: Set<String> = setOf("geometry"),
        val ratio: Float = 1f,
        val flip: String? = null,
    )

    fun keyformOffKeyNote() : String? = keyformOffKeyNoteImpl()
    fun isTargetOffKey() : Boolean = isTargetOffKeyImpl()
    fun snapSelectedTargetToNearestKey() = snapSelectedTargetToNearestKeyImpl()
    /** How many points the keyform tools would keep to: 0 when they write the whole shape. */
    fun keyformPointCount(): Int = keyformTarget()?.first?.let { keyformPoints(it).size } ?: 0

    fun keyformInterpolationAxes() : List<String> = keyformInterpolationAxesImpl()
    /** A parameter's display name. */
    fun parameterLabel(id: String): String = (preview ?: editSource)?.parameters?.firstOrNull { it.id.raw == id }?.name?.ifBlank { null } ?: id

    fun objectLabel(id: String) : String = objectLabelImpl(id)
    fun canCopyKeyform(): Boolean = keyformTarget() != null

    fun copyKeyform() = copyKeyformImpl()
    fun keyformClipboardLabel() : String = keyformClipboardLabelImpl()
    fun keyformPasteDestinations() : List<String> = keyformPasteDestinationsImpl()
    fun keyformPasteFits(clip: KeyformClip, destination: String, channels: Set<String> = setOf("geometry")) : Boolean = keyformPasteFitsImpl(clip, destination, channels)
    fun keyformPastePairs(channels: Set<String> = setOf("geometry")) : List<Pair<KeyformClip, String?>> = keyformPastePairsImpl(channels)
    /** Why the last paste wrote less than asked, for the paste dialog; null when it wrote everything. */
    var keyformPasteProblem by mutableStateOf<String?>(null)
        internal set

    internal fun keyformPasteCommands(pairs: List<Pair<KeyformClip, String?>> = keyformPastePairs(), options: KeyformPasteOptions = KeyformPasteOptions()) : List<JsonObject> = keyformPasteCommandsImpl(pairs, options)
    internal fun keyformToolCommands(action: KeyformToolAction, parameter: String? = null) : List<JsonObject> = keyformToolCommandsImpl(action, parameter)
    internal fun runKeyformCommands(commands: List<JsonObject>) = runKeyformCommandsImpl(commands)
    /** Runs [action] as one history step. */
    fun runKeyformTool(action: KeyformToolAction, parameter: String? = null) = runKeyformCommands(keyformToolCommands(action, parameter))

    /** The objects in hand multi-key editing reaches, as `kind:id` references. */
    fun multiKeyTargets(): List<String> = keyformTargets().map { "${it.first.kind}:${it.first.id}" }

    fun multiKeyAxes(targets: List<String> = multiKeyTargets()) : Map<String, List<Float>> = multiKeyAxesImpl(targets)
    fun multiKeyCount(targets: List<String>, ranges: Map<String, Set<Float>>) : Int = multiKeyCountImpl(targets, ranges)
    /** Subdivision count (N×N bicubic Bezier patches) of the unified Transform-Warp Cage. Default 2×2. */
    var transformCageDivisions by mutableStateOf(2)

    /** Ephemeral UI projection of the active Transform-Warp Cage (never persisted in scene/v3). */
    var transformCage by mutableStateOf<TransformCage?>(null)
        internal set

    internal var cageDragging = false
    internal var cageAnchorDragging = false
    internal var cageCommitInFlight = false
    internal var autoFittedCage: TransformCage? = null
    internal var cageAtPress: TransformCage? = null
    internal var cageTargetsAtPress: List<CanvasTarget> = emptyList()
    internal var cagePressWorlds: Map<String, FloatArray> = emptyMap()
    internal var cagePendingLayerArgs: PendingLayerMoveArgs? = null
    internal var cageReadout: String? = null

    fun supportsTransformCage(source: PuppetModel? = editSource ?: preview) : Boolean = supportsTransformCageImpl(source)
    internal fun activeTransformCage( source: PuppetModel? = if (cageDragging || cageCommitInFlight) original ?: editSource ?: preview else editSource ?: preview,) : TransformCage? = activeTransformCageImpl(source)
    fun resetTransformCage() = resetTransformCageImpl()
    fun changeTransformCageDivisions(n: Int) = changeTransformCageDivisionsImpl(n)
    internal fun revealedCageAnchors(extraSticky: Pair<Int, Int>? = null) : Set<Pair<Int, Int>> = revealedCageAnchorsImpl(extraSticky)
    // Lightweight compatibility adapters for existing tests and shortcuts.
    fun canBeginTemporaryWarp(): Boolean = isRigMode && (editSource ?: preview)?.let { transformTargets(it).isNotEmpty() } == true

    fun beginTemporaryWarp(carried: Map<String, Collection<Int>>? = null) = beginTemporaryWarpImpl(carried)
    fun endTemporaryWarp() = resetTransformCage()

    fun temporaryWarpScreen(viewport: CanvasViewport): List<Offset> =
        activeTransformCage()?.anchorScreenList(viewport).orEmpty()

    internal var softReachKey: List<Any?>? = null
    internal var softReach: Map<String, FloatArray> = emptyMap()

    fun softSelectionReach(viewport: CanvasViewport) : Map<String, FloatArray> = softSelectionReachImpl(viewport)
    fun topology(action: String, picked: Set<Int>? = null, edges: Set<MeshElement.Edge> = emptySet(), anchors: List<MeshRefinementOps.KnifeAnchor> = emptyList(), select: Set<Int>? = null, precomputedOutcome: io.github.psd2live.rig.edit.TopologyOpResult? = null) = topologyImpl(action, picked, edges, anchors, select, precomputedOutcome)
    fun reconnectMesh() = reconnectMeshImpl()
    fun deleteMeshSelection() = deleteMeshSelectionImpl()
    fun selectOutline(inner: Boolean = false) = selectOutlineImpl(inner)
    fun finishKnife() = finishKnifeImpl()
    fun knifeAnchorScreen(anchor: MeshRefinementOps.KnifeAnchor, t: CanvasTarget, viewport: CanvasViewport) : Offset? = knifeAnchorScreenImpl(anchor, t, viewport)
    fun finishPath() = finishPathImpl()
    fun extendPath() = extendPathImpl()
    fun preciseTransform(vp: CanvasViewport? = null, first: Float, second: Float = 0f, scaleMode: Boolean = false, rotateMode: Boolean = false) = preciseTransformImpl(vp, first, second, scaleMode, rotateMode)
    fun deletePathPoint() = deletePathPointImpl()
    fun selectAll(invert: Boolean = false) = selectAllImpl(invert)
    fun selectLinked() = selectLinkedImpl()
    /** The interior tool's handles, guides and the line being drawn. */
    val interiorTool = InteriorCanvasTool(this)

    /** The feature tool's handles on the fitted eyes, brows and mouth. */
    val featureTool = FeatureCanvasTool(this)

    /** The simulation obstacle tool: capsule colliders riding non-target meshes. */
    val simObstacleTool = io.github.psd2live.ui.simulation.SimulationObstacleTool(this)

    /** Paints per-vertex cloth/hair collision behavior (solid, directed keep-out edge, or free overlap/opening). */
    val simCollisionPaintTool = io.github.psd2live.ui.simulation.SimulationCollisionPaintTool(this)

    /** The simulation texture-direction brush: paints cloth grain axes per triangle. */
    val simTextureDirectionTool = io.github.psd2live.ui.simulation.SimulationTextureDirectionTool(this)

    /** Esc with the interior tool: its own gesture steps back first, without ending the audition the way [cancel] does. */
    fun cancelInterior(): Boolean = interiorTool.cancel().also { if (it) dragging = false }

    /** The swing handle under a drag; the swing session itself lives on the view model. */
    var swingHandle by mutableStateOf<io.github.psd2live.core.SwingGizmo.Handle?>(null)
        internal set

    /** The swing handle under the pointer; drives handle highlight and cursor without Compose Snapshot churn. */
    @Volatile internal var swingHoverBacking: io.github.psd2live.core.SwingGizmo.Handle? = null
    var swingHover: io.github.psd2live.core.SwingGizmo.Handle?
        get() { flushPendingHover(); return swingHoverBacking }
        internal set(value) { if (swingHoverBacking != value) { swingHoverBacking = value; notifyOverlayDraw() } }

    /** Whether a swing handle is being dragged; its preview updates must not read as the document changing. */
    val swingDragging: Boolean get() = swingHandle != null

    fun swingScreen(point: Pair<Float, Float>, viewport: CanvasViewport) = swingScreenImpl(point, viewport)
    fun swingHandles(viewport: CanvasViewport) : List<Pair<io.github.psd2live.core.SwingGizmo.Handle, Offset>> = swingHandlesImpl(viewport)
    fun swingTargets() : List<String> = swingTargetsImpl()
    fun warpCreateParentIsWarp() : Boolean = warpCreateParentIsWarpImpl()
    fun rotationScopeIds() : Pair<Set<String>, Set<String>> = rotationScopeIdsImpl()
    fun editMeshTargets(source: PuppetModel? = preview ?: editSource) : List<CanvasTarget> = editMeshTargetsImpl(source)
    internal fun activeEditMeshLayerIds() : LinkedHashSet<String> = activeEditMeshLayerIdsImpl()
    internal var weldSource: List<io.github.psd2live.rig.model.Glue>? = null
    internal var weldCached = WeldGroups.EMPTY

    fun weldGroups() : WeldGroups = weldGroupsImpl()
    /** The glued point [vertex] belongs to is hovered, picked and moved as one. */
    @Volatile internal var hoveredMeshVertexBacking: MeshVertex? = null
    var hoveredMeshVertex: MeshVertex?
        get() { flushPendingHover(); return hoveredMeshVertexBacking }
        set(value) { if (hoveredMeshVertexBacking != value) { hoveredMeshVertexBacking = value; notifyOverlayDraw() } }

    internal var meshStroke: CanvasDeformStroke.Session? = null

    /** Live deform-brush weights of each edited mesh, for the overlay's wash. */
    @Volatile internal var activeMeshBrushWeightsBacking: Map<String, FloatArray> = emptyMap()
    var activeMeshBrushWeights: Map<String, FloatArray>
        get() = activeMeshBrushWeightsBacking
        set(value) {
            if (activeMeshBrushWeightsBacking !== value && !(activeMeshBrushWeightsBacking.isEmpty() && value.isEmpty())) {
                activeMeshBrushWeightsBacking = value
                notifyOverlayDraw()
            }
        }

    fun brushPreviewWeights(viewport: CanvasViewport) : Map<String, FloatArray> = brushPreviewWeightsImpl(viewport)
    /** A brush weight [w] as the share of a full dab it is, 0..1, for the reach rings. */
    fun reachShown(w: Float): Float = if (w <= 0.0001f) 0f else if (strength > 0.001f) (w / strength).coerceIn(0f, 1f) else w.coerceIn(0f, 1f)

    internal var hoverReachKey: List<Any?>? = null
    internal var hoverReach: Map<String, FloatArray> = emptyMap()

    fun brushHoverReach(viewport: CanvasViewport) : Map<String, FloatArray> = brushHoverReachImpl(viewport)
    fun selectInflateMode(mode: InflateMode) = selectInflateModeImpl(mode)
    fun updateInflatePinRadius(value: Float) = updateInflatePinRadiusImpl(value)
    fun updateInflatePinStrength(value: Float) = updateInflatePinStrengthImpl(value)
    fun inflatePinScreenCenter(viewport: CanvasViewport) : Offset? = inflatePinScreenCenterImpl(viewport)
    fun inflatePinStrengthHandleScreen(viewport: CanvasViewport) : Offset? = inflatePinStrengthHandleScreenImpl(viewport)
    fun confirmInflatePin(onDone: (() -> Unit)? = null) : Boolean = confirmInflatePinImpl(onDone)
    fun cancelInflatePin() : Boolean = cancelInflatePinImpl()
    fun glueMeshCount(): Int = selectedMeshIds().size

    fun glueMeshPair() : Pair<String, String>? = glueMeshPairImpl()
    fun glueAlreadyBound() : Boolean = glueAlreadyBoundImpl()
    fun meshLabel(drawableId: String): String =
        model.drawables.firstOrNull { it.id.raw == drawableId }?.name ?: drawableId

    fun swapGlueEnds() = swapGlueEndsImpl()
    fun applyGlue() = applyGlueImpl()
    fun glueSelectedVertices() = glueSelectedVerticesImpl()
    fun remergeGlue() = remergeGlueImpl()
    fun glueWeights(drawableId: String) : FloatArray? = glueWeightsImpl(drawableId)
    fun glueRoleColor(drawableId: String) : androidx.compose.ui.graphics.Color? = glueRoleColorImpl(drawableId)
    fun editMeshColors() : Map<String, androidx.compose.ui.graphics.Color> = editMeshColorsImpl()
    fun weightBindingMeshTargets() : List<CanvasTarget> = weightBindingMeshTargetsImpl()
    fun openUnifiedWeightBinding( drawableId: String? = null, sourceKind: WeightBindingSourceKind = WeightBindingSourceKind.DEFORMER_CHAIN, sourceId: String? = null, influenceId: String? = null, crossLayerSync: Boolean = weightSyncCrossLayer,) = openUnifiedWeightBindingImpl(drawableId, sourceKind, sourceId, influenceId, crossLayerSync)
    fun removeMeshInfluence(drawableId: String, influenceId: String?, sourceKind: WeightBindingSourceKind, sourceId: String?) = removeMeshInfluenceImpl(drawableId, influenceId, sourceKind, sourceId)
    fun vertexGroupWeights(drawableId: String) : FloatArray? = vertexGroupWeightsImpl(drawableId)
    fun paintedWeights(drawableId: String) : FloatArray? = paintedWeightsImpl(drawableId)
    internal val weightStrokePoints = mutableListOf<io.github.psd2live.core.CanvasBrushPoint>()
    internal var weightStrokePose: Map<String, Float>? = null
    fun weightBrushPreview(viewport: CanvasViewport) : Map<String, FloatArray> = weightBrushPreviewImpl(viewport)
    fun weightUnderCursor(viewport: CanvasViewport) : Pair<Offset, Float>? = weightUnderCursorImpl(viewport)
    fun fillVertexGroup(value: Float) = fillVertexGroupImpl(value)
    fun invertVertexGroup() = invertVertexGroupImpl()
    fun deleteVertexGroup() = deleteVertexGroupImpl()
    internal var gluePreviewKey: String? = null
    internal var gluePreviewCached: List<Pair<Float, Float>> = emptyList()

    fun gluePreviewPoints() : List<Pair<Float, Float>> = gluePreviewPointsImpl()
    fun gluePreviewMarks(viewport: CanvasViewport): List<Offset> =
        gluePreviewPoints().map { (x, y) -> Offset(viewport.x(x).toFloat(), viewport.yFromWorld(y).toFloat()) }

    fun pickSkeletonDrawable(pos: Offset, viewport: CanvasViewport) : String? = pickSkeletonDrawableImpl(pos, viewport)
    internal fun hoveredObjectInfo() : Pair<String, PickCandidateKind>? = hoveredObjectInfoImpl()
    fun press(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean = false) : Boolean = pressImpl(pos, viewport, shift, alt, ctrl)
    fun move(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean = false, ctrl: Boolean = false) = moveImpl(pos, viewport, shift, alt, ctrl)
    fun release() = releaseImpl()
    fun beginBrushAdjust(pos: Offset, shift: Boolean = false) : Boolean = beginBrushAdjustImpl(pos, shift)
    fun updateBrushAdjust(pos: Offset) = updateBrushAdjustImpl(pos)
    fun endBrushAdjust(cancel: Boolean) = endBrushAdjustImpl(cancel)
    fun doubleClick(pos: Offset, viewport: CanvasViewport) : Boolean = doubleClickImpl(pos, viewport)
    fun finishSelection(viewport: CanvasViewport) = finishSelectionImpl(viewport)
    fun changePath(update: (DeformPath) -> DeformPath) = changePathImpl(update)
    fun pointElementModes(): Boolean = pointElementModesImpl()
    fun showCanvasMode(mode: CanvasMode) = showCanvasModeImpl(mode)
}
