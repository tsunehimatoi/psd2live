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

internal fun CanvasEditor.requestLiveRedraw() {
    if (suppressLiveRedrawRequest) return
    if (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) {
        io.github.psd2live.render.SkiaGpu.requestAllRedraws()
    } else {
        liveDrawFallbackTick.intValue++
    }
}

internal inline fun CanvasEditor.batchLiveNotifications(inFrameRender: Boolean = false, block: () -> Unit) {
    val prevSuppress = suppressLiveRedrawRequest
    if (inFrameRender) suppressLiveRedrawRequest = true
    batchingOverlayDepth++
    try {
        block()
    } finally {
        batchingOverlayDepth--
        if (batchingOverlayDepth == 0) {
            val artDirty = batchedArtDirty
            val overlayDirty = batchedOverlayDirty
            batchedArtDirty = false
            batchedOverlayDirty = false
            if (artDirty) {
                artDrawVersion++
                overlayDrawVersion++
                requestLiveRedraw()
            } else if (overlayDirty) {
                overlayDrawVersion++
                requestLiveRedraw()
            }
        }
        suppressLiveRedrawRequest = prevSuppress
    }
}

internal fun CanvasEditor.notifyArtDrawImpl() {
    if (batchingOverlayDepth > 0) {
        batchedArtDirty = true
        return
    }
    artDrawVersion++
    overlayDrawVersion++
    requestLiveRedraw()
}

internal fun CanvasEditor.notifyOverlayDrawImpl() {
    if (batchingOverlayDepth > 0) {
        batchedOverlayDirty = true
        return
    }
    overlayDrawVersion++
    requestLiveRedraw()
}

internal fun CanvasEditor.canCoalesceActiveDrag(shift: Boolean) : Boolean {
    val hasDriver = (canvasComposited && io.github.psd2live.render.SkiaGpu.hasActiveCompositor()) || hasFallbackFrameDriver
    if (!hasDriver) return false
    if (!dragging || busy || !moved) return false
    val stroke = meshStroke
    if (stroke != null) {
        return stroke.request.action == CanvasDeformStroke.Action.BRUSH ||
            stroke.request.action == CanvasDeformStroke.Action.SMOOTH ||
            stroke.request.action == CanvasDeformStroke.Action.INFLATE
    }
    if (swingHandle != null || interiorTool.dragging || featureTool.dragging ||
        simObstacleTool.dragging || simCollisionPaintTool.dragging || simTextureDirectionTool.dragging ||
        anchorDragging ||
        tool == CanvasTool.ARTMESH_SPLIT || subdividing ||
        glueStroking || weightStroking || isPainting || brushSelecting ||
        marquee.isNotEmpty() ||
        placementHandle != PlacementHandle.NONE
    ) {
        return false
    }
    return boxDrag || cageDragging || tool == CanvasTool.SELECT ||
        activeBezierAnchor != null || activeBezierHandle != null ||
        poseDrag != null || pathDragging
}

internal fun CanvasEditor.flushPendingDrag(inFrameRender: Boolean = false) {
    if (!hasPendingDragState || flushingDrag) return
    val vp = pendingDragViewport
    val pos = pendingDragPos
    val shift = pendingDragShift
    val alt = pendingDragAlt
    val ctrl = pendingDragCtrl
    hasPendingDragState = false
    pendingDragViewport = null
    if (vp == null) return
    val prevSuppress = suppressLiveRedrawRequest
    if (inFrameRender) suppressLiveRedrawRequest = true
    flushingDrag = true
    try {
        move(pos, vp, shift, alt, ctrl)
    } finally {
        flushingDrag = false
        suppressLiveRedrawRequest = prevSuppress
    }
}

internal fun CanvasEditor.clearPendingDrag() {
    hasPendingDragState = false
    pendingDragViewport = null
    dragEvaluatedThisFrame = false
}

internal fun CanvasEditor.onFrameBeginImpl() {
    hoverEvaluatedThisFrame = false
    dragEvaluatedThisFrame = false
    if (hasPendingHoverState) {
        flushPendingHover(inFrameRender = true)
        onHoverFlushed?.invoke()
    }
    if (hasPendingDragState) {
        flushPendingDrag(inFrameRender = true)
    }
}

internal fun CanvasEditor.flushPendingHover(inFrameRender: Boolean = false) {
    if (!hasPendingHoverState || flushingHover) return
    val vp = pendingHoverViewport
    val pos = pendingHoverPos
    val ctrl = pendingHoverCtrl
    val shift = pendingHoverShift
    hasPendingHoverState = false
    pendingHoverViewport = null
    if (vp == null) return
    flushingHover = true
    try {
        applyHoverNow(pos, vp, ctrl, shift, inFrameRender = inFrameRender)
    } finally {
        flushingHover = false
    }
}
