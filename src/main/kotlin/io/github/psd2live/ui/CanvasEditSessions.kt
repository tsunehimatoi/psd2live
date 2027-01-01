/**
 * Interactive ArtMesh split pen session hit-testing, Bezier curve editing, and commit handlers for [CanvasEditor].
 */
package io.github.psd2live.ui

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.core.import.Cmo3ModelImport
import io.github.psd2live.core.SplitBezierAnchor
import io.github.psd2live.core.SplitCutCurve
import io.github.psd2live.core.SplitMeshRebuildMode
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.i18n.tr

/** What the pointer is hovering over in [ArtMeshSplitSession]. */
internal sealed interface SplitPenHit {
    data class Anchor(val curveId: String, val anchorIndex: Int) : SplitPenHit
    data class HandleIn(val curveId: String, val anchorIndex: Int) : SplitPenHit
    data class HandleOut(val curveId: String, val anchorIndex: Int) : SplitPenHit
    data class Segment(val curveId: String, val segmentIndex: Int, val t: Float, val canvasPos: Pair<Float, Float>) : SplitPenHit
}

/** Active drag gesture inside [ArtMeshSplitSession]. */
internal sealed interface SplitPenDrag {
    data class PullingNewHandle(val curveId: String, val anchorIndex: Int) : SplitPenDrag
    data class MovingAnchor(val curveId: String, val anchorIndex: Int, val lastCanvas: Pair<Float, Float>) : SplitPenDrag
    data class MovingHandleIn(val curveId: String, val anchorIndex: Int) : SplitPenDrag
    data class MovingHandleOut(val curveId: String, val anchorIndex: Int) : SplitPenDrag
}

// ─── ArtMesh Split Session (PS Pen Bezier Cutting) ──────────────────────────

internal fun CanvasEditor.ensureSplitSession(): ArtMeshSplitSession? {
    val t = target()?.takeIf { it.kind == "mesh" } ?: return null
    val existing = splitSession
    if (existing != null && existing.drawableId == t.id) return existing
    val preview = state.previewModel ?: return null
    val authored = preview.authored.rig
    val drawable = authored.puppet.drawables.firstOrNull { it.id.raw == t.id }
        ?: preview.rig.puppet.drawables.firstOrNull { it.id.raw == t.id }
        ?: return null
    val mesh = drawable.mesh ?: return null
    val layerId = authored.ownLayerIdByDrawableId[drawable.id.raw]
        ?: preview.rig.ownLayerIdByDrawableId[drawable.id.raw]
        ?: return null
    val sourceLayer = preview.analysis.source.layers.firstOrNull { it.id.raw == layerId }
        ?: preview.analysis.layers.firstOrNull { it.source.id.raw == layerId }?.source
        ?: return null
    val canvasCoords = Cmo3ModelImport.textureCanvas(preview, drawable, authored.puppet)
    val session = ArtMeshSplitSession(
        drawableId = drawable.id.raw,
        layerId = layerId,
        layerName = sourceLayer.name.ifBlank { drawable.name },
        sourceLayer = sourceLayer,
        originalMesh = mesh,
        canvasCoords = canvasCoords,
        scope = paintWork,
    )
    splitSession = session
    return session
}

internal fun CanvasEditor.discardSplitSession() {
    splitSession?.cancelPreview()
    splitSession = null
    splitDragState = null
    splitHoverScreen = null
    splitHoverTarget = null
}

internal fun CanvasEditor.commitSplitSession(mode: SplitMeshRebuildMode = SplitMeshRebuildMode.LOCAL_REBUILD) {
    val session = splitSession ?: return
    if (busy) return
    session.finishCurrentCurve()
    val validCurves = session.curves.filter { it.anchors.size >= 2 }
    if (validCurves.isEmpty() || session.regions.size < 2) {
        error = tr("editor.split.needTwoRegions")
        return
    }
    val names = session.regions.indices.map { i -> session.pieceName(i).trim().ifBlank { "${session.layerName}_${i + 1}" } }
    val seen = HashMap<String, Int>()
    val uniqueNames = names.map { base ->
        val count = seen[base] ?: 0
        seen[base] = count + 1
        if (count == 0) base else "${base}_${count + 1}"
    }
    viewModel.commitArtMeshSplit(session.layerId, validCurves, uniqueNames, mode) {
        discardSplitSession()
    }
}

internal fun CanvasEditor.splitCanvasToScreen(cx: Float, cy: Float, viewport: CanvasViewport): Offset =
    Offset((viewport.offsetX + cx * viewport.scale).toFloat(), (viewport.offsetY + cy * viewport.scale).toFloat())

internal fun CanvasEditor.splitScreenToCanvas(pos: Offset, viewport: CanvasViewport): Pair<Float, Float> =
    viewport.canvasX(pos.x) to viewport.canvasY(pos.y)

internal fun CanvasEditor.hitTestSplitPen(session: ArtMeshSplitSession, pos: Offset, viewport: CanvasViewport): SplitPenHit? {
    val hitRadius = 9f
    val sel = session.selectedCurve
    if (sel != null) {
        for ((idx, a) in sel.anchors.withIndex()) {
            val ap = splitCanvasToScreen(a.x, a.y, viewport)
            val hpOut = splitCanvasToScreen(a.handleOutX, a.handleOutY, viewport)
            if ((hpOut - ap).getDistance() > 2f && (hpOut - pos).getDistance() <= hitRadius) {
                return SplitPenHit.HandleOut(sel.id, idx)
            }
            val hpIn = splitCanvasToScreen(a.handleInX, a.handleInY, viewport)
            if ((hpIn - ap).getDistance() > 2f && (hpIn - pos).getDistance() <= hitRadius) {
                return SplitPenHit.HandleIn(sel.id, idx)
            }
        }
    }
    val ordered = if (sel != null) listOf(sel) + session.curves.filter { it.id != sel.id } else session.curves
    for (curve in ordered) {
        for ((idx, a) in curve.anchors.withIndex()) {
            val ap = splitCanvasToScreen(a.x, a.y, viewport)
            if ((ap - pos).getDistance() <= hitRadius) {
                return SplitPenHit.Anchor(curve.id, idx)
            }
        }
    }
    val (cx, cy) = splitScreenToCanvas(pos, viewport)
    val segTolCanvas = (8f / viewport.scale).toFloat().coerceAtLeast(2f)
    for (curve in ordered) {
        val hit = SplitCutCurve.nearestOnCurve(curve, cx, cy) ?: continue
        if (hit.third <= segTolCanvas) {
            val (a, b) = curve.segmentEndpoints(hit.first)
            val pt = SplitCutCurve.evalCubic(a, b, hit.second)
            return SplitPenHit.Segment(curve.id, hit.first, hit.second, pt)
        }
    }
    return null
}

internal fun CanvasEditor.hoverArtMeshSplit(pos: Offset, viewport: CanvasViewport) {
    val session = ensureSplitSession() ?: return
    splitHoverScreen = pos
    splitHoverTarget = hitTestSplitPen(session, pos, viewport)
}

internal fun CanvasEditor.pressArtMeshSplit(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean): Boolean {
    val session = ensureSplitSession() ?: return false
    val hit = hitTestSplitPen(session, pos, viewport)
    val (cx, cy) = splitScreenToCanvas(pos, viewport)
    splitLastAltHeld = alt

    if (session.drawingCurve) {
        val activeId = session.selectedCurveId
        val active = session.selectedCurve
        if (active != null && activeId != null) {
            if (hit is SplitPenHit.Anchor && hit.curveId == activeId && hit.anchorIndex == 0 && active.anchors.size >= 3) {
                session.closeCurve(activeId)
                return true
            }
            val newIdx = active.anchors.size
            session.appendAnchor(activeId, SplitBezierAnchor(cx, cy))
            splitDragState = SplitPenDrag.PullingNewHandle(activeId, newIdx)
            dragging = true
            return true
        }
    }

    when (hit) {
        is SplitPenHit.HandleOut -> {
            splitDragState = SplitPenDrag.MovingHandleOut(hit.curveId, hit.anchorIndex)
            dragging = true
            return true
        }
        is SplitPenHit.HandleIn -> {
            splitDragState = SplitPenDrag.MovingHandleIn(hit.curveId, hit.anchorIndex)
            dragging = true
            return true
        }
        is SplitPenHit.Anchor -> {
            if (alt) {
                session.deleteAnchor(hit.curveId, hit.anchorIndex)
                return true
            }
            session.selectedCurveId = hit.curveId
            splitDragState = SplitPenDrag.MovingAnchor(hit.curveId, hit.anchorIndex, cx to cy)
            dragging = true
            return true
        }
        is SplitPenHit.Segment -> {
            if (session.selectedCurveId == hit.curveId || shift) {
                session.insertAnchorOnSegment(hit.curveId, hit.segmentIndex, hit.t)
            } else {
                session.selectedCurveId = hit.curveId
            }
            return true
        }
        null -> {
            val id = session.startNewCurve(SplitBezierAnchor(cx, cy))
            splitDragState = SplitPenDrag.PullingNewHandle(id, 0)
            dragging = true
            return true
        }
    }
}

internal fun CanvasEditor.dragArtMeshSplit(pos: Offset, viewport: CanvasViewport, alt: Boolean): Boolean {
    val session = splitSession ?: return false
    val drag = splitDragState ?: return false
    val (cx, cy) = splitScreenToCanvas(pos, viewport)
    val mirror = !alt
    val next = when (drag) {
        is SplitPenDrag.PullingNewHandle -> session.curves.map { c ->
            if (c.id != drag.curveId || drag.anchorIndex !in c.anchors.indices) c else {
                val updated = c.anchors.toMutableList()
                updated[drag.anchorIndex] = updated[drag.anchorIndex].withHandleOut(cx, cy, mirrorIn = mirror)
                c.copy(anchors = updated)
            }
        }
        is SplitPenDrag.MovingHandleOut -> session.curves.map { c ->
            if (c.id != drag.curveId || drag.anchorIndex !in c.anchors.indices) c else {
                val updated = c.anchors.toMutableList()
                val a = updated[drag.anchorIndex]
                updated[drag.anchorIndex] = a.withHandleOut(cx, cy, mirrorIn = mirror && a.smooth)
                c.copy(anchors = updated)
            }
        }
        is SplitPenDrag.MovingHandleIn -> session.curves.map { c ->
            if (c.id != drag.curveId || drag.anchorIndex !in c.anchors.indices) c else {
                val updated = c.anchors.toMutableList()
                val a = updated[drag.anchorIndex]
                updated[drag.anchorIndex] = a.withHandleIn(cx, cy, mirrorOut = mirror && a.smooth)
                c.copy(anchors = updated)
            }
        }
        is SplitPenDrag.MovingAnchor -> {
            val dx = cx - drag.lastCanvas.first
            val dy = cy - drag.lastCanvas.second
            splitDragState = drag.copy(lastCanvas = cx to cy)
            session.curves.map { c ->
                if (c.id != drag.curveId || drag.anchorIndex !in c.anchors.indices) c else {
                    val updated = c.anchors.toMutableList()
                    updated[drag.anchorIndex] = updated[drag.anchorIndex].movedBy(dx, dy)
                    c.copy(anchors = updated)
                }
            }
        }
    }
    session.updateTransient(next, session.selectedCurveId)
    splitHoverScreen = pos
    return true
}

internal fun CanvasEditor.releaseArtMeshSplit(): Boolean {
    if (splitDragState == null) return false
    splitDragState = null
    dragging = false
    splitSession?.commitTransient()
    return true
}
