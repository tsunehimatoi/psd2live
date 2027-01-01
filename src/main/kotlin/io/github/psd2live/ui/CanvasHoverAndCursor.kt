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

internal fun CanvasEditor.setHoveredItem(layerId: String?, deformerId: String?) {
    var changed = false
    if (hoveredLayerIdBacking != layerId) { hoveredLayerIdBacking = layerId; changed = true }
    if (hoveredDeformerIdBacking != deformerId) { hoveredDeformerIdBacking = deformerId; changed = true }
    if (changed) notifyArtDraw()
}

/** Whether the Edit overlay renders cursor-following visuals (brush ring, hover pill, drag readout, etc.). */
internal fun CanvasEditor.overlayTracksCursor() : Boolean {
    if (dragging || adjustingBrush || drawingPath || knifing || pointing) return true
    if (hierarchyMode == EditHierarchyMode.PAINT) return true
    if (tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.GLUE || tool == CanvasTool.WEIGHT_PAINT ||
        tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.ARTMESH_SPLIT ||
        tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION
    ) return true
    if (inObjectFocus && (hoveredLayerIdBacking != null || hoveredDeformerIdBacking != null) && pickMenu == null) return true
    if (hoveredHandleBacking != BoundingHandle.NONE || hoveredCageHandleBacking != CageHandle.None) return true
    return false
}

/** Whether the pointer is over one of the editor's own handles, which a press takes before a guide. */
internal fun CanvasEditor.hoversHandleImpl() : Boolean = hoveredVertex != null || hoveredMeshVertex != null || hoveredPathPoint != null ||
    hoveredHandle != BoundingHandle.NONE || hoveredCageHandle != CageHandle.None ||
    hoveredBezierAnchor != null || hoveredBezierHandle != null ||
    swingHover != null || placementHover != BoundingHandle.NONE

internal fun CanvasEditor.clearHoverImpl() {
    hasPendingHoverState = false
    pendingHoverViewport = null
    batchLiveNotifications {
        cursor = null
        interiorTool.clearHover()
        featureTool.clearHover()
        simObstacleTool.clearHover()
        simCollisionPaintTool.clearHover()
        simTextureDirectionTool.clearHover()
        altHeld = false
        hoveredVertex = null; hoveredMeshVertex = null
        hoveredPathPoint = null
        hoveredHandle = BoundingHandle.NONE
        hoveredCageHandle = CageHandle.None
        stickyCageAnchorBacking = null
        meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
        meshAddHoveredEdge = null; meshAddPreviewBlocked = false
        placementHover = BoundingHandle.NONE
        hoveredBezierAnchor = null
        hoveredBezierHandle = null
        stickyBezierHoverAnchor = null
        poseHover = null
        isHoveringObject = false
        // The hierarchy panel publishes the same pair from its own hover, so only retract a highlight
        // this editor actually put up — a tool switch must not blink out the panel's.
        if (hoveredPickBacking != null) setHoveredItem(null, null)
        hoveredPick = null
        shrinks = inflateInvert
    }
}

internal fun CanvasEditor.updateHoverImpl(pos: Offset, viewport: CanvasViewport, ctrl: Boolean, shift: Boolean) {
    if (dragging) {
        cursor = pos
        hasPendingHoverState = false
        pendingHoverViewport = null
        return
    }
    val hasCoalescingDriver = (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) || hasFallbackFrameDriver
    if (hasCoalescingDriver) {
        val movedCursor = cursorBacking != pos
        cursorBacking = pos
        pendingHoverPos = pos
        pendingHoverViewport = viewport
        pendingHoverCtrl = ctrl
        pendingHoverShift = shift
        hasPendingHoverState = true
        // Always wake the next frame so onFrameBegin() flushes pendingHoverPos (never deadlocks when
        // moving from empty space onto an object) while coalescing 240Hz/1000Hz pointer storms to 1 hit-test/frame.
        if (movedCursor && overlayTracksCursor()) notifyOverlayDraw() else requestLiveRedraw()
        return
    }
    val movedCursor = cursorBacking != pos
    cursorBacking = pos
    hasPendingHoverState = false
    pendingHoverViewport = null
    hoverEvaluatedThisFrame = true
    applyHoverNow(pos, viewport, ctrl, shift, inFrameRender = false)
    if (movedCursor && overlayTracksCursor()) notifyOverlayDraw()
}

internal fun CanvasEditor.applyHoverNow(
    pos: Offset,
    viewport: CanvasViewport,
    ctrl: Boolean,
    shift: Boolean,
    inFrameRender: Boolean,
) = batchLiveNotifications(inFrameRender = inFrameRender) {
    val prevBezierAnchor = hoveredBezierAnchorBacking
    val prevBezierHandle = hoveredBezierHandleBacking
    val prevStickyBezierAnchor = stickyBezierHoverAnchorBacking
    val prevVertex = hoveredVertexBacking
    val prevMeshVertex = hoveredMeshVertexBacking
    val prevPathPoint = hoveredPathPointBacking
    val prevHandle = hoveredHandleBacking
    val prevCageHandle = hoveredCageHandleBacking
    val prevStickyCageAnchor = stickyCageAnchorBacking
    val prevPick = hoveredPickBacking
    val prevSwing = swingHoverBacking
    val prevPlacement = placementHoverBacking
    val prevInflatePinHandle = hoveredInflatePinHandleBacking
    try {
        runHoverHitTests(pos, viewport, ctrl, shift)
    } finally {
        if (hoveredBezierAnchorBacking != prevBezierAnchor ||
            hoveredBezierHandleBacking != prevBezierHandle ||
            stickyBezierHoverAnchorBacking != prevStickyBezierAnchor ||
            hoveredVertexBacking != prevVertex ||
            hoveredMeshVertexBacking != prevMeshVertex ||
            hoveredPathPointBacking != prevPathPoint ||
            hoveredHandleBacking != prevHandle ||
            hoveredCageHandleBacking != prevCageHandle ||
            stickyCageAnchorBacking != prevStickyCageAnchor ||
            hoveredPickBacking != prevPick ||
            swingHoverBacking != prevSwing ||
            placementHoverBacking != prevPlacement ||
            hoveredInflatePinHandleBacking != prevInflatePinHandle
        ) {
            notifyOverlayDraw()
        }
    }
}

internal fun CanvasEditor.runHoverHitTests(pos: Offset, viewport: CanvasViewport, ctrl: Boolean, shift: Boolean) {
    if (knifing) {
        target()?.takeIf { it.kind == "mesh" }?.let { knifeAnchor(pos, it, viewport, shift) }
    }
    if (pointing && !dragging) {
        target()?.takeIf { it.kind == "mesh" }?.let { hoverMeshAdd(pos, it, viewport) }
    }
    if (tool == CanvasTool.MESH_DELETE && !dragging) {
        target()?.takeIf { it.kind == "mesh" }?.let { hoverMeshDelete(pos, it, viewport) }
    }
    if (tool == CanvasTool.ARTMESH_SPLIT && !dragging) {
        hoverArtMeshSplit(pos, viewport)
    }
    if (tool == CanvasTool.SUBDIVIDE && !dragging) {
        subdivideEdges = target()?.takeIf { it.kind == "mesh" }?.let { edgesWithin(pos, pos, it, viewport) }.orEmpty()
    }
    if (dragging) return
    if (posing()) {
        hoverPose(pos, viewport)
        return
    }
    if (tool == CanvasTool.INTERIOR) {
        interiorTool.hover(pos, viewport)
        return
    }
    if (tool == CanvasTool.FEATURE) {
        featureTool.hover(pos, viewport)
        return
    }
    if (tool == CanvasTool.SIM_OBSTACLE) {
        simObstacleTool.hover(pos, viewport)
        return
    }
    if (tool == CanvasTool.SIM_COLLISION_PAINT) {
        simCollisionPaintTool.hover(pos)
        return
    }
    if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
        simTextureDirectionTool.hover(pos)
        return
    }
    hoveredBezierAnchorBacking = null
    hoveredBezierHandleBacking = null
    val prevStickyForBezier = stickyBezierHoverAnchorBacking
    stickyBezierHoverAnchorBacking = null
    hoveredVertexBacking = null; hoveredMeshVertexBacking = null
    hoveredPathPointBacking = null
    hoveredHandleBacking = BoundingHandle.NONE
    hoveredCageHandleBacking = CageHandle.None
    val prevStickyCage = stickyCageAnchorBacking
    stickyCageAnchorBacking = null
    hoveredInflatePinHandleBacking = InflatePinHandle.NONE
    isHoveringObjectBacking = false
    hoveredPickBacking = null
    if (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN && hasActiveInflatePin) {
        hoveredInflatePinHandle = hitTestInflatePinHandle(pos, viewport)
        return
    }
    // A swing session locks the canvas, so nothing under the cursor is advertised as pickable.
    val swing = viewModel.swingSession
    if (swing != null) {
        setHoveredItem(null, null)
        swingHover = swingHandle ?: if (swing.busy) null else hitSwingHandle(pos, viewport)
        return
    }
    swingHover = null

    // A Warp or Layer ghost owns the canvas while it is placed, as its press does.
    placementHover = BoundingHandle.NONE
    placement?.takeIf { it.kind == CreatePlacementKind.WARP }?.let { p ->
        placementHover = placementFrameOf(p, viewport)?.let { transformHandleAt(pos, it, PLACEMENT_HANDLES) } ?: BoundingHandle.NONE
        return
    }

    if (tool in CREATION_TOOLS) {
        if (tool == CanvasTool.GLUE) {
            // The glue brush works on the edit set; hovering it must not advertise object picks.
        } else if (tool == CanvasTool.CREATE_DEFORM_PATH) {
            val t = target()
            if (t != null && t.kind == "mesh") {
                hoveredPathPoint = pathControlHit(pos, t, viewport)?.second
            }
        }
        return
    }

    if (tool == CanvasTool.TRANSFORM) {
        if (hitTestTransformOverlay(pos, viewport, prevStickyCage, includeBody = true) ||
            (!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT)
        ) return
    }

    // Unified Rig mode (DEFORM / legacy SELECT): cleanly separated into Object Focus vs Element Focus.
    // Skeleton bones never steal normal hover/clicks in Rig mode (Alt+Left-drag inline pose handles bones).
    if (isRigMode) {
        val t = target()
        if (inElementFocus) {
            // Element Focus: highlight only the hovered vertex/handle without flashing the whole object frame.
            setHoveredItem(null, null)
            if (t != null && t.kind == "warp") {
                if (2 in editLevels) {
                    val (bestHandle, bestAnchor) = hitTestBezier(pos, t, viewport, prevStickyForBezier)
                    if (bestHandle != null) {
                        hoveredBezierHandle = bestHandle
                        stickyBezierHoverAnchor = bestHandle.first to bestHandle.second
                        return
                    }
                    if (bestAnchor != null) {
                        hoveredBezierAnchor = bestAnchor
                        stickyBezierHoverAnchor = bestAnchor
                        return
                    }
                    if (prevStickyForBezier != null && isInBezierHandleCorridor(pos, prevStickyForBezier, t, viewport)) {
                        stickyBezierHoverAnchor = prevStickyForBezier
                    }
                }
                if (drawsTransformBox && hitTestTransformFrame(pos, viewport, includeBody = false)) return
                if (1 in editLevels) {
                    updatePointHover(pos, viewport, t)
                    if (hoveredVertex != null) return
                }
                if (drawsTransformBox && hitTestTransformFrame(pos, viewport, includeBody = true)) return
            } else if (t != null && t.kind == "mesh") {
                if (tool !in DEFORM_BRUSH_TOOLS && paths().isNotEmpty()) {
                    val hit = pathControlHit(pos, t, viewport, onlyActive = activePath != null)
                        ?: pathControlHit(pos, t, viewport, onlyActive = false)
                    if (hit != null) {
                        hoveredPathPoint = hit.second
                        return
                    }
                }
                if (drawsTransformBox && hitTestTransformOverlay(pos, viewport, prevStickyCage, includeBody = false)) return
                updatePointHover(pos, viewport, t)
                if (tool !in DEFORM_BRUSH_TOOLS && (hoveredVertex != null || hoveredMeshVertex != null)) return
                if (drawsTransformBox && hitTestTransformOverlay(pos, viewport, prevStickyCage, includeBody = true)) return
                if (tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM || tool in DEFORM_BRUSH_TOOLS) {
                    hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                        hoveredPick = HierarchyPick(layerId = other)
                        isHoveringObject = true
                        if (tool !in DEFORM_BRUSH_TOOLS) setHoveredItem(other, null)
                    }
                }
            } else if (t != null && t.kind == "rotation") {
                updatePointHover(pos, viewport, t)
            }
            if (tool in DEFORM_BRUSH_TOOLS && hoveredPick == null && hoveredHandle == BoundingHandle.NONE) {
                hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                    hoveredPick = HierarchyPick(layerId = other)
                    isHoveringObject = true
                }
            }
            return
        }

        // Object Focus: TransformCage / TransformBox handles and body own hover on the selected object; outside it, preview hovered object.
        if (tool == CanvasTool.SELECT && drawsTransformBox &&
            hitTestTransformOverlay(pos, viewport, prevStickyCage, includeBody = true)
        ) return
        if (t != null && t.kind == "rotation") {
            updatePointHover(pos, viewport, t)
            if (hoveredVertex != null) return
        }
        if (tool == CanvasTool.SELECT) {
            val pick = objectPick(pos, viewport, ctrl)
            hoveredPick = pick
            isHoveringObject = pick != null
            setHoveredItem(pick?.layerId, pick?.deformerId)
        } else if (tool in DEFORM_BRUSH_TOOLS) {
            if (t != null) updatePointHover(pos, viewport, t)
            hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                hoveredPick = HierarchyPick(layerId = other)
                isHoveringObject = true
            }
        } else if (tool in SELECTION_TOOLS) {
            val hit = layerCandidates(pos, viewport).firstOrNull()
            isHoveringObject = hit != null
            setHoveredItem(hit, null)
        } else if (t != null) {
            updatePointHover(pos, viewport, t)
        }
        return
    }

    if (hierarchyMode == EditHierarchyMode.SIMULATE && tool in WEIGHT_TOOLS) {
        hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
            hoveredPick = HierarchyPick(layerId = other)
            isHoveringObject = true
        }
        return
    }
    if (hierarchyMode == EditHierarchyMode.PAINT && tool in PAINT_BRUSH_TOOLS) {
        hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
            hoveredPick = HierarchyPick(layerId = other)
            isHoveringObject = true
        }
        return
    }

    val t = target() ?: return

    if (hierarchyMode == EditHierarchyMode.EDIT) {
        if (t.kind == "mesh" && tool !in DEFORM_BRUSH_TOOLS && paths().isNotEmpty()) {
            val hit = pathControlHit(pos, t, viewport, onlyActive = activePath != null)
                ?: pathControlHit(pos, t, viewport, onlyActive = false)
            if (hit != null) {
                hoveredPathPoint = hit.second
                return
            }
        }
        if (drawsTransformBox) {
            activeTransformCage()?.let { cage ->
                val ringHit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = false)
                if (ringHit != CageHandle.None) {
                    hoveredCageHandle = ringHit
                    return
                }
            }
        }
        updatePointHover(pos, viewport, t)
        if (drawsTransformBox && hoveredVertex == null && hoveredMeshVertex == null && hoveredHandle == BoundingHandle.NONE) {
            activeTransformCage()?.let { cage ->
                val bodyHit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = true)
                if (bodyHit != CageHandle.None) {
                    hoveredCageHandle = bodyHit
                    return
                }
            }
        }
        if (t.kind == "mesh" && (
            ((tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM) &&
                hoveredVertex == null && hoveredMeshVertex == null && hoveredHandle == BoundingHandle.NONE && hoveredCageHandle == CageHandle.None) ||
            tool in DEFORM_BRUSH_TOOLS
        )) {
            hoveredOtherArtMeshLayer(pos, viewport)?.let { other ->
                hoveredPick = HierarchyPick(layerId = other)
                isHoveringObject = true
                if (tool !in DEFORM_BRUSH_TOOLS) setHoveredItem(other, null)
            }
        }
    }
}

internal fun CanvasEditor.hitTestTransformFrame(pos: Offset, viewport: CanvasViewport, includeBody: Boolean) : Boolean {
    val frame = transformFrame(viewport)
    val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
    val matched = handle != BoundingHandle.NONE && (includeBody || handle != BoundingHandle.BODY)
    if (matched) hoveredHandle = handle
    return matched
}

internal fun CanvasEditor.hitTestTransformOverlay(
    pos: Offset,
    viewport: CanvasViewport,
    prevStickyCage: Pair<Int, Int>?,
    includeBody: Boolean,
) : Boolean {
    val cage = activeTransformCage()
    if (cage != null) {
        val hit = hitTestTransformCage(pos, viewport, cage, prevStickyCage, includeBody = includeBody)
        if (hit != CageHandle.None) {
            hoveredCageHandle = hit
            return true
        }
        return false
    }
    return hitTestTransformFrame(pos, viewport, includeBody = includeBody)
}

/**
 * Hover for the two point tools: the box's handle ring first, then the nearest point.
 *
 * The ring wins because it is drawn on top of the artwork — a point sitting under a handle would
 * otherwise fight the grab the pointer is visibly over. The frame is built from the points already
 * screened here rather than from [transformFrame], which would screen them a second time on every
 * pointer move.
 */
internal fun CanvasEditor.updatePointHover(pos: Offset, viewport: CanvasViewport, t: CanvasTarget?) {
    val usesCage = drawsTransformBox && activeTransformCage() != null
    if (editsMeshes()) {
        val frame = if (usesCage) null else transformFrame(viewport)
        hoveredHandle = frame?.let { transformRingAt(pos, it) } ?: BoundingHandle.NONE
        val hit = if (hoveredHandle != BoundingHandle.NONE) null else pickEditVertex(pos, viewport)
        hoveredMeshVertex = hit
        hoveredVertex = hit?.takeIf { it.mesh == t?.id }?.index
        return
    }
    hoveredMeshVertex = null
    val points = if (t != null) screen(t.geometry.points, t, viewport) else emptyList()
    // A rotation deformer never gets a box, so its points are screened for the vertex hover alone.
    val frame = if (usesCage) null else transformFrame(viewport)
    hoveredHandle = frame?.let { transformRingAt(pos, it) } ?: BoundingHandle.NONE
    hoveredVertex = if (hoveredHandle != BoundingHandle.NONE || points.isEmpty()) null
    else points.indices.minByOrNull { (points[it] - pos).getDistance() }?.takeIf { (points[it] - pos).getDistance() <= 10f }
}

/** The pointer the canvas should show right now, derived from the tool and what is under it. */
internal fun CanvasEditor.activeCursorImpl() : java.awt.Cursor {
    flushPendingHover()
    val arrow = java.awt.Cursor.getDefaultCursor()
    val hand = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
    val cross = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.CROSSHAIR_CURSOR)
    val move = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.MOVE_CURSOR)
    if (space) return if (dragging) move else hand
    // A swing session locks the canvas to its handles, so the tool's own pointer never applies.
    if (viewModel.swingSession != null) return if (swingHandle != null || swingHover != null) hand else arrow
    if (tool == CanvasTool.INTERIOR) return if (interiorTool.cursorHand()) hand else cross
    if (tool == CanvasTool.FEATURE) return if (featureTool.cursorHand()) hand else cross
    if (tool == CanvasTool.SIM_OBSTACLE) return if (simObstacleTool.cursorHand()) hand else cross
    if (tool == CanvasTool.SIM_COLLISION_PAINT) return cross
    if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) return cross
    if (eyedropperArmed) return CanvasCursors.eyedropper
    // The selection and the gradient are drawn point to point, so they aim with a cross.
    if (hierarchyMode == EditHierarchyMode.PAINT && (tool == CanvasTool.PAINT_SELECT || tool == CanvasTool.PAINT_GRADIENT)) return cross
    if (dragging) {
        if (placementHandle == PlacementHandle.BOX) return CanvasCursors.transform(placementBoxHandle, 0f)
        if (marquee.isNotEmpty()) return cross
        if (tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.SUBDIVIDE || knifing) return cross
        if (cageDragging || cageAnchorDragging) return CanvasCursors.cage(activeCageHandle, transformCage?.frameAngleDeg ?: frameAngle)
        if (boxDrag || anchorDragging) return CanvasCursors.transform(activeHandle, frameAngle)
        if (activeBezierAnchor != null || activeBezierHandle != null || poseDrag != null) return hand
        return move
    }
    if (placementHover != BoundingHandle.NONE) return CanvasCursors.transform(placementHover, 0f)
    if (tool in CREATION_TOOLS) {
        return if (tool == CanvasTool.GLUE) hand else cross
    }
    if (tool == CanvasTool.BRUSH_SELECT || tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.SUBDIVIDE || knifing || tool == CanvasTool.MESH_DELETE) return cross
    // Pure Add/Connect tool always aims with a crisp crosshair (never pretends to be a grab arrow).
    if (pointing) return cross
    if (tool == CanvasTool.LASSO_SELECT) return cross
    // Painting gets no crosshair: the cursor is exactly where the tip ring already is, and a cross
    // over the pixels being judged is worse than no mark at all.

    if (hoveredBezierHandle != null || hoveredBezierAnchor != null || poseHover != null) return hand
    if (hoveredCageHandle != CageHandle.None) return CanvasCursors.cage(hoveredCageHandle, transformCage?.frameAngleDeg ?: frameAngle)
    if (hoveredHandle != BoundingHandle.NONE) return CanvasCursors.transform(hoveredHandle, frameAngle)
    if (hoveredVertex != null || hoveredMeshVertex != null || hoveredPathPoint != null) return hand

    if (isRigMode) {
        if (tool == CanvasTool.SELECT) return if (isHoveringObject) hand else arrow
    } else {
        if (tool == CanvasTool.SELECT) return arrow
    }
    return arrow
}

internal fun CanvasEditor.displayNameForPick(pick: HierarchyPick) : String? {
    val preview = state.previewModel ?: return null
    val source = preview.rig.puppet
    pick.deformerId?.let { id ->
        return source.deformers.firstOrNull { it.id.raw == id }?.name?.ifBlank { id } ?: id
    }
    pick.layerId?.let { id ->
        val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == id }
        return drawable?.name?.ifBlank { id } ?: id
    }
    return null
}

internal fun CanvasEditor.hoveredObjectInfoImpl() : Pair<String, PickCandidateKind>? {
    val pick = pickMenuHovered ?: hoveredPick ?: return null
    val preview = state.previewModel ?: return null
    val source = preview.rig.puppet
    pick.deformerId?.let { id ->
        val deformer = source.deformers.firstOrNull { it.id.raw == id } ?: return null
        val kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP
        return (deformer.name.ifBlank { id }) to kind
    }
    pick.layerId?.let { id ->
        val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == id }
        return (drawable?.name?.ifBlank { id } ?: id) to PickCandidateKind.MESH
    }
    return null
}
