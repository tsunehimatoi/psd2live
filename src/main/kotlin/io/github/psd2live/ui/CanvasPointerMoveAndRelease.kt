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

internal fun CanvasEditor.moveImpl(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) {
    val effectiveCtrl = ctrl || ctrlAtPress
    this.viewport = viewport
    updateHover(pos, viewport, ctrl, shift)
    shrinks = if (dragging && tool == CanvasTool.INFLATE) shrinkAtPress else inflateInvert xor alt
    weightAltHeld = alt
    if (!dragging || busy) return
    swingHandle?.let { handle -> dragSwing(handle, pos, viewport); previous = pos; return }
    if (interiorTool.dragging) { interiorTool.move(pos, viewport); previous = pos; return }
    if (featureTool.dragging) { featureTool.move(pos, viewport); previous = pos; return }
    if (simObstacleTool.dragging) { simObstacleTool.move(pos, viewport, shift); previous = pos; return }
    if (simCollisionPaintTool.dragging) { simCollisionPaintTool.move(pos, viewport); previous = pos; return }
    if (simTextureDirectionTool.dragging) { simTextureDirectionTool.move(pos, viewport); previous = pos; return }
    val pendingPick = pendingEditObjectPick
    if (pendingPick != null) {
        if ((pos - pendingPick.startPos).getDistance() <= EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX) {
            return
        }
        // Dragging past threshold commits to a pure vertex marquee on the currently edited mesh(es).
        pendingEditObjectPick = null
        if (!additive && !subtractive) {
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
        }
    }
    val pendingBrush = pendingBrushObjectPick
    if (pendingBrush != null) {
        val dist = (pos - pendingBrush.startPos).getDistance()
        val timedOut = gestureClockMs() - pendingBrush.pressedAtMs > BRUSH_CLICK_MAX_MS
        if (dist <= EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX && !timedOut) {
            return
        }
        // Past click threshold or hold duration: stay on current target(s) and sculpt normally.
        pendingBrushObjectPick = null
        if (tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
            if (!startDeferredDeformStroke(pendingBrush.startPos, viewport, shift, alt, effectiveCtrl)) {
                pendingBrushUsesEditMeshes = false
                return
            }
        }
        pendingBrushUsesEditMeshes = false
    }
    if (tool in DEFORM_BRUSH_TOOLS && meshStroke == null && !cageDragging && !cageAnchorDragging && !boxDrag &&
        inflatePinDragHandle == InflatePinHandle.NONE && poseDrag == null
    ) {
        return
    }
    moved = moved || (pos - start).getDistance() > 2f
    if (!moved) return
    if (!flushingDrag && canCoalesceActiveDrag(shift)) {
        pendingDragPos = pos
        pendingDragViewport = viewport
        pendingDragShift = shift
        pendingDragAlt = alt
        pendingDragCtrl = ctrl
        hasPendingDragState = true
        requestLiveRedraw()
        return
    } else if (!flushingDrag) {
        hasPendingDragState = false
        pendingDragViewport = null
    }

    if (cageAnchorDragging) {
        cageAtPress?.let { base ->
            transformCage = base.withAnchorDraggedTo(pos, viewport)
            notifyOverlayDraw()
        }
        previous = pos
        return
    }

    if (cageDragging) {
        moveCageDrag(pos, viewport, shift, alt, effectiveCtrl)
        previous = pos
        return
    }

    if (inflatePinDragHandle != InflatePinHandle.NONE) {
        dragInflatePin(pos, viewport)
        previous = pos
        return
    }

    if (poseDrag != null) {
        dragPose(pos, viewport, ik = shift)
        previous = pos
        return
    }

    if (anchorDragging) {
        selectionFrame(viewport)?.let { frame ->
            transformAnchor = frame.anchorDraggedTo(pos)?.let { anchorKey() to it }
        }
        return
    }

    if (tool == CanvasTool.ARTMESH_SPLIT && dragArtMeshSplit(pos, viewport, altHeld)) {
        previous = pos
        return
    }
    if (meshAddDragStartVertex != null) {
        meshAddDragCurrent = pos
        if ((pos - meshAddPressPos).getDistance() >= 4f) meshAddDragMoved = true
        targetAtPress?.let { t -> hoverMeshAdd(pos, t, viewport) }
        previous = pos
        return
    }
    if (meshErasing) {
        targetAtPress?.let { t ->
            val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
            val (hitVerts, hitEdges) = collectMeshEraserHits(previous, pos, t, viewport, mesh)
            meshEraserVertices = meshEraserVertices + hitVerts
            meshEraserEdges = meshEraserEdges + hitEdges
        }
        previous = pos
        return
    }
    if (meshDeleteClickPending) {
        cursor = pos
        previous = pos
        return
    }

    if (subdividing) {
        targetAtPress?.let { t -> subdivideEdges = subdivideEdges + edgesWithin(previous, pos, t, viewport) }
        previous = pos
        return
    }

    if (glueStroking) {
        accumulateGlueHits(previous, pos, viewport)
        previous = pos
        return
    }

    if (weightStroking) {
        cursor = pos
        dragWeightTool(previous, pos, viewport)
        previous = pos
        return
    }

    if (hierarchyMode == EditHierarchyMode.PAINT && isPainting) {
        paintStrokeCurrent = pos
        // A pick scrubs: the colour follows the pointer for as long as the button is held.
        if (isSampling) {
            pickColorAt(pos, viewport, secondary = samplingSecondary)
        } else if (tool in PAINT_BRUSH_TOOLS) {
            // The stabilizer's tip trails the pointer; with it off the tip is the pointer.
            val tipAt = paintStabilizerInHand?.add(pos.x, pos.y)?.let { Offset(it.first, it.second) } ?: pos
            applyLiveSegment(lastPaintPoint ?: tipAt, tipAt, erase = tool == CanvasTool.PAINT_ERASER)
            lastPaintPoint = tipAt
        } else if (tool == CanvasTool.PAINT_SELECT) {
            movePaintSelect(pos, viewport)
        } else if (tool == CanvasTool.PAINT_TRANSFORM) {
            movePaintTransform(pos, viewport, shift, alt)
        }
        return
    }

    if (placement != null && placementHandle != PlacementHandle.NONE && placementDragStart != null && placementDragSnapshot != null) {
        applyPlacementDrag(pos, viewport, shift, alt)
        return
    }

    if (activeBezierHandle != null) {
        val (br, bc, dir) = activeBezierHandle!!
        val t = targetAtPress ?: return; val source = original ?: return
        val handleStart = activeBezierHandleStart ?: start
        val (lx, ly) = local(handleStart + (straightened(pos, shift) - start), t, viewport)
        bezierState?.moveHandle(br, bc, dir, lx, ly, smooth = !alt)
        if (applyBezierPreview(source, t, effectiveCtrl)) previous = pos
        return
    }

    if (activeBezierAnchor != null) {
        val (br, bc) = activeBezierAnchor!!
        val t = targetAtPress ?: return; val source = original ?: return
        val at = straightened(pos, shift)
        val (lx, ly) = local(at, t, viewport)
        val (prevLx, prevLy) = local(previous, t, viewport)
        bezierState?.moveAnchor(br, bc, lx - prevLx, ly - prevLy)
        // The anchor moves by steps from the last point, so that point is the straightened one.
        if (applyBezierPreview(source, t, effectiveCtrl)) previous = at
        return
    }

    if (tool == CanvasTool.BRUSH_SELECT && editsMeshes()) {
        val r = (radius * viewport.scale).toFloat()
        val from = previous
        val hits = editVerticesWhere(viewport) { (it - pos).getDistance() <= r || distanceToSegment(it, from, pos) <= r }
        selection = mergedSelection(hits, add = !alt, subtract = alt)
        previous = pos
        return
    }

    if (tool == CanvasTool.BRUSH_SELECT) {
        val t = target() ?: return
        val points = screen(t.geometry.points, t, viewport)
        val r = (radius * viewport.scale).toFloat()
        val hits = points.indices.filter { (points[it] - pos).getDistance() <= r || distanceToSegment(points[it], previous, pos) <= r }.toSet()
        vertices = if (alt) vertices - hits else vertices + hits
        previous = pos
        return
    }

    if (marquee.isNotEmpty()) {
        marquee = if (selectionStyle == SelectionStyle.LASSO) marquee + pos else listOf(start, pos)
        return
    }

    if (meshStroke != null) {
        try { moveMeshStroke(pos, viewport, shift, effectiveCtrl) } catch (failure: Exception) {
            endMeshStroke(); dragging = false; preview = null; pending = null; pendingObjects = emptyList()
            targetAtPress = null; original = null; gestureState = null; error = failure.message
        }
        return
    }

    val t = targetAtPress ?: return; val source = original ?: return
    // Shift keeps a move straight; a box's scale and a rotation's arm already give it a meaning of their own.
    val straight = shift && if (boxDrag) activeHandle == BoundingHandle.BODY else !(t.kind == "rotation" && vertices == setOf(1))
    @Suppress("NAME_SHADOWING") val pos = snappedDrag(pos, t, viewport).let { if (straight) straightened(it, true) else it }

    try {
        if (boxDrag) {
            val targets = objectTargets.ifEmpty { listOfNotNull(t) }
            if (targets.isEmpty() || initialScreenPoints.size != targets.size) return
            val editing = editsMeshGeometry()
            // A selection that spans one point - a vertex, or a glued point - has no box; it is dragged
            // directly, which is only meaningful for the Edit / multi-mesh Element point tools.
            val b0 = initialBounds
            if (b0 == null && !editing && !editsMeshes()) return
            val result = b0?.let {
                TransformDrag(activeHandle, it, framePivotAtPress, frameAngleAtPress, start, frameAnchorAtPress).apply(pos, axis, shift, alt)
            }
            if (result != null) {
                currentDragBounds = result.bounds
                frameAngle = result.frameAngle
            }
            val delta = pos - start
            val worlds = targets.map { it.mapping.localToWorld(it.geometry.points) }
            val movedSets = targets.mapIndexed { itemIndex, item ->
                val indices = dragIndices.getOrElse(itemIndex) { (0 until item.count).toSet() }
                val world = worlds[itemIndex]
                val pressPoints = initialScreenPoints[itemIndex]
                val moved = HashSet<Int>()
                for (i in indices) {
                    if (i !in pressPoints.indices) continue
                    val dest = result?.destination(pressPoints[i]) ?: (pressPoints[i] + delta)
                    world[i * 2] = ((dest.x - viewport.offsetX) / viewport.scale).toFloat()
                    world[i * 2 + 1] = -((dest.y - viewport.offsetY) / viewport.scale).toFloat()
                    moved += i
                }
                // Soft selection: each point around the picked ones takes its share of the move its own place makes.
                softWeightsAtPress.getOrNull(itemIndex)?.let { weights ->
                    for (i in pressPoints.indices) {
                        val w = weights.getOrElse(i) { 0f }
                        if (i in indices || w <= 0f) continue
                        val full = result?.destination(pressPoints[i]) ?: (pressPoints[i] + delta)
                        val dest = pressPoints[i] + (full - pressPoints[i]) * w
                        world[i * 2] = ((dest.x - viewport.offsetX) / viewport.scale).toFloat()
                        world[i * 2 + 1] = -((dest.y - viewport.offsetY) / viewport.scale).toFloat()
                        moved += i
                    }
                }
                moved
            }
            // A glued point is one point: all of its members land on one spot, whatever the gesture.
            if (editing) keepWeldsTogether(targets, worlds, movedSets)
            val localPointsList = targets.mapIndexed { itemIndex, item ->
                item.mapping.worldToLocalLinearized(worlds[itemIndex], item.geometry.points, item.geometry.points, movedSets[itemIndex])
            }
            val frozenCtrl = effectiveCtrl
            pendingObjectsBacking = emptyList()
            pendingObjectsSupplier = {
                targets.mapIndexed { itemIndex, item -> geometryCommand(item, localPointsList[itemIndex], frozenCtrl) }
            }
            pendingLayers = null
            pendingLayerArgs = if (objectMode && !editing) PendingLayerMoveArgs(targets, worlds, movedSets) else null
            var nextPreview = source
            for (itemIndex in targets.indices) {
                nextPreview = applyGeometryCommandDirect(nextPreview, targets[itemIndex], localPointsList[itemIndex], ctrl = frozenCtrl)
            }
            preview = nextPreview
            return
        }

        if (pathDragging && activePath != null && pathPoint >= 0 && pathPointsInteractive()) {
            val path = source.deformPaths.firstOrNull { it.id == activePath }
            if (path != null && pathPoint in path.points.indices) {
                val seed = DeformPathTools.positions(path, t.geometry.points)[pathPoint]
                val dest = local(pos, t, viewport, seed)
                if (hierarchyMode == EditHierarchyMode.DEFORM) {
                    val points = DeformPathTools.positions(path, t.geometry.points).toMutableList()
                    points[pathPoint] = dest
                    val cmd = geometryCommand(t, DeformPathTools.deform(t.geometry.points, source.deformPaths, path.id, points, io.github.psd2live.rig.model.deformPathCanvasScaleRig(source, source.drawables.single { it.id == path.drawableId })))
                    preview = SceneCommandApplier.apply(source, cmd)
                    pending = cmd
                } else {
                    // EDIT / create: rebind control point only — mesh geometry stays put.
                    val corner = path.points[pathPoint].corner
                    val rebound = DeformPathTools.bind(t.geometry.points, t.indices, dest.first, dest.second, corner)
                    val updated = path.copy(
                        points = path.points.mapIndexed { i, p -> if (i == pathPoint) rebound else p },
                    )
                    val cmd = SceneCommandApplier.encodeDeformPath(updated)
                    preview = SceneCommandApplier.apply(source, cmd)
                    pending = cmd
                }
                previous = pos
                return
            }
        }

        if (t.kind == "rotation" && 0 in vertices) {
            // The pivot is parent-local, but the arm is a rigid model-unit offset.
            // Translating both as warp UV points changes the arm's angle and length.
            val base = t.geometry.points
            val pivot = screen(base, t, viewport)[0] + (pos - start)
            val moved = placementScreenToLocal(pivot, viewport, t.mapping, base[0] to base[1])
            val dx = moved.first - base[0]
            val dy = moved.second - base[1]
            val pts = floatArrayOf(moved.first, moved.second, base[2] + dx, base[3] + dy)
            pendingBacking = null
            pendingSupplier = { geometryCommand(t, pts) }
            preview = applyGeometryCommandDirect(source, t, pts); previous = pos
            return
        }

        if (t.kind == "rotation" && vertices == setOf(1)) {
            val base = t.geometry.points
            val origin = Offset(base[0], base[1])
            val arm = Offset(base[2], base[3])
            val pointer = local(pos, t, viewport, base[2] to base[3]).let { Offset(it.first, it.second) }
            val endpoint = if (alt) {
                origin + (arm - origin) * ((pointer - origin).getDistance().coerceAtLeast(1e-4f) / (arm - origin).getDistance().coerceAtLeast(1e-4f))
            } else CanvasGestureGeometry.direction(origin, pointer, (arm - origin).getDistance(), shift)
            if ((endpoint - origin).getDistance() < 1e-5f) return
            val pts = floatArrayOf(origin.x, origin.y, endpoint.x, endpoint.y)
            val keepScale = !alt
            pendingBacking = null
            pendingSupplier = {
                if (!keepScale) geometryCommand(t, pts)
                else JsonObject(geometryCommand(t, pts) + ("keep_scale" to JsonPrimitive(true)))
            }
            preview = applyGeometryCommandDirect(source, t, pts, keepScale = keepScale); previous = pos
            return
        }

        // Brush gestures use the captured neutral session above. This is the select-tool translation.
        val base = t.geometry.points
        val points = screen(base, t, viewport); val world = t.mapping.localToWorld(base)
        val picked = vertices.filter { it in points.indices }.toSet()
        val delta = pos - start
        if (picked.isEmpty()) { previous = pos; return }
        // Soft selection carries the points around the picked ones by their share of the move.
        val weights = if (softSelectionActive()) softSelectionWeights(points, picked, (softRadius * viewport.scale).toFloat(), brushFalloff) else null
        val affected = if (weights == null) picked else points.indices.filterTo(HashSet()) { weights[it] > 0f }
        for (i in affected) {
            val destination = points[i] + delta * (weights?.get(i) ?: 1f)
            world[i * 2] = ((destination.x - viewport.offsetX) / viewport.scale).toFloat()
            world[i * 2 + 1] = -((destination.y - viewport.offsetY) / viewport.scale).toFloat()
        }
        val localPts = t.mapping.worldToLocal(world, base, affected)
        val frozenCtrl = effectiveCtrl
        pendingBacking = null
        pendingSupplier = { geometryCommand(t, localPts, frozenCtrl) }
        preview = applyGeometryCommandDirect(source, t, localPts, ctrl = frozenCtrl); previous = pos
    } catch (e: Exception) { error = e.message }
}

internal fun CanvasEditor.releaseImpl() {
    try { releaseGesture() }
    finally {
        if (!busy) { capturedEditPose = null; capturedCorrectionMode = null; capturedEditStage = null }
        val restore = pendingSpringRestoreTool
        if (restore != null && !dragging) {
            pendingSpringRestoreTool = null
            activateTool(restore)
        }
    }
}

internal fun CanvasEditor.releaseGesture() {
    flushPendingDrag()
    dragEvaluatedThisFrame = false
    if (!dragging) return
    if (anchorDragging) {
        anchorDragging = false
        dragging = false
        activeHandle = BoundingHandle.NONE
        return
    }
    if (cageAnchorDragging) {
        cageAnchorDragging = false
        dragging = false
        activeCageHandle = CageHandle.None
        cageAtPress = null
        return
    }
    if (cageDragging) {
        releaseCageDrag()
        return
    }
    if (inflatePinDragHandle != InflatePinHandle.NONE) {
        inflatePinDragHandle = InflatePinHandle.NONE
        dragging = false
        return
    }
    if (swingHandle != null) {
        swingHover = swingHandle
        swingHandle = null
        dragging = false
        return
    }
    if (interiorTool.dragging) {
        interiorTool.release()
        dragging = false
        return
    }
    if (featureTool.dragging) {
        featureTool.release()
        dragging = false
        return
    }
    if (simObstacleTool.dragging) {
        simObstacleTool.release()
        dragging = false
        return
    }
    if (simCollisionPaintTool.dragging) {
        simCollisionPaintTool.release()
        dragging = false
        return
    }
    if (simTextureDirectionTool.dragging) {
        simTextureDirectionTool.release()
        dragging = false
        return
    }
    if (poseDrag != null) {
        endPose()
        dragging = false
        return
    }
    if (tool == CanvasTool.ARTMESH_SPLIT && releaseArtMeshSplit()) {
        return
    }
    if (meshAddDragStartVertex != null) {
        viewport?.let { releaseMeshAdd(it) } ?: cancel()
        return
    }
    if (meshErasing || meshDeleteClickPending) {
        viewport?.let { releaseMeshDelete(it) } ?: cancel()
        return
    }

    if (subdividing) {
        subdividing = false
        dragging = false
        val covered = subdivideEdges
        subdivideEdges = emptySet()
        targetAtPress = null; original = null
        if (covered.isNotEmpty()) topology("subdivide", edges = covered)
        return
    }

    if (weightStroking) {
        val pendingBrush = pendingBrushObjectPick
        pendingBrushObjectPick = null
        pendingBrushUsesEditMeshes = false
        weightStroking = false
        dragging = false
        if (pendingBrush != null && !moved && weightStroke.isEmpty()) {
            val isShortClick = gestureClockMs() - pendingBrush.pressedAtMs <= BRUSH_CLICK_MAX_MS
            weightStroke = emptyMap()
            weightGradient = null
            weightStrokePose = null
            weightStrokePoints.clear()
            if (isShortClick) applyPendingBrushArtMeshPick(pendingBrush)
            return
        }
        commitWeightStroke()
        return
    }

    if (glueStroking) {
        glueStroking = false
        dragging = false
        val hitsA = glueStrokeA
        val hitsB = glueStrokeB
        glueStrokeA = emptySet()
        glueStrokeB = emptySet()
        if (hitsA.isEmpty() && hitsB.isEmpty()) return
        // Weights and ungluing only touch pairs that exist; without a glue there is nothing to do.
        val onlyPairs = glueSubTool == GlueSubTool.WEIGHT || (glueSubTool == GlueSubTool.BRUSH && glueErasing)
        if (onlyPairs && !glueAlreadyBound()) return
        when (glueSubTool) {
            GlueSubTool.WEIGHT -> commitGlueEdit("weights", hitsA, hitsB)
            GlueSubTool.REMERGE -> commitGlueEdit("remerge", hitsA, hitsB)
            GlueSubTool.BRUSH -> commitGlueEdit(if (glueErasing) "unglue" else "brush", hitsA, hitsB)
        }
        return
    }

    if (hierarchyMode == EditHierarchyMode.PAINT && isPainting) {
        val session = paintSession
        val vp = viewport

        // The gesture ends here whatever landing it throws: the error is shown and the tool is free again.
        try { if (session != null && vp != null) {
            val clip = java.awt.Rectangle(0, 0, session.docWidth, session.docHeight)
            when {
                isSampling -> Unit // a pick draws nothing, so there is no stroke to record
                tool in PAINT_BRUSH_TOOLS -> {
                    // The pixels are already on the layer: this is what makes the gesture one
                    // stroke in the history rather than one per segment.
                    val toolName = when (tool) {
                        CanvasTool.PAINT_ERASER -> tr("editor.paint.strokeEraser")
                        CanvasTool.PAINT_PENCIL -> tr("editor.paint.strokePencil")
                        CanvasTool.PAINT_BLUR -> tr("editor.paint.strokeBlur")
                        else -> tr("editor.paint.strokeBrush")
                    }
                    // The stabilized tip catches up with where the pointer came up.
                    paintStabilizerInHand?.finish()?.forEach { (x, y) ->
                        val tipAt = Offset(x, y)
                        applyLiveSegment(lastPaintPoint ?: tipAt, tipAt, erase = tool == CanvasTool.PAINT_ERASER)
                        lastPaintPoint = tipAt
                    }
                    paintStabilizerInHand = null
                    session.recordStroke(toolName)
                }
                tool == CanvasTool.PAINT_SELECT -> releasePaintSelect(vp)
                tool == CanvasTool.PAINT_TRANSFORM -> paintTransformHandle = null
                tool == CanvasTool.PAINT_GRADIENT -> releasePaintGradient(vp)
                tool == CanvasTool.PAINT_SHAPE -> {
                    val s = paintStrokeStart
                    val c = paintStrokeCurrent
                    // The corners are in canvas space and not clipped to the layer: a shape dragged
                    // off the edge is still the shape the artist drew, and the raster trims it.
                    val p0 = if (s != null) screenToCanvasPoint(s, vp) else null
                    val p1 = if (c != null) screenToCanvasPoint(c, vp) else null
                    val shape = paintShape
                    if (p0 != null && p1 != null) {
                        val x0 = floor(p0.first).toInt()
                        val y0 = floor(p0.second).toInt()
                        val x1 = floor(p1.first).toInt()
                        val y1 = floor(p1.second).toInt()
                        val shapeStrokeWidth = (paintSize / paintPixelsPerUnit).coerceIn(1f, 512f)
                        session.shape(x0, y0, x1, y1, shape, paintColor, paintOpacity,
                            shapeStrokeWidth, paintShapeFilled && shape.canFill, tr(shape.strokeLabelKey), paintLockAlpha)
                    }
                }
                else -> {}
            }
        } } finally {
            isSampling = false
            isPainting = false
            paintStrokeStart = null
            paintStrokeCurrent = null
            paintStabilizerInHand = null
            dragging = false
            targetAtPress = null
            original = null
        }
        return
    }

    val pendingBrush = pendingBrushObjectPick
    if (pendingBrush != null) {
        pendingBrushObjectPick = null
        pendingBrushUsesEditMeshes = false
        val isShortClick = !moved && gestureClockMs() - pendingBrush.pressedAtMs <= BRUSH_CLICK_MAX_MS
        dragging = false; ctrlAtPress = false
        activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
        pending = null; pendingObjects = emptyList(); objectTargets = emptyList()
        targetAtPress = null; original = null; preview = null; gestureState = null
        endTransformBox()
        if (isShortClick) applyPendingBrushArtMeshPick(pendingBrush)
        return
    }

    if (meshStroke != null) { finishDeformStroke(); return }

    dragging = false; ctrlAtPress = false; axis = null; activeHandle = BoundingHandle.NONE
    initialBounds = null
    initialScreenPoints = emptyList()
    boxDrag = false; dragIndices = emptyList(); softWeightsAtPress = emptyList()
    activeBrushWeights = null; activeBrushCenter = null; endMeshStroke()
    endPathDrag()

    if (placementHandle != PlacementHandle.NONE) {
        placementHandle = PlacementHandle.NONE
        placementDragStart = null
        placementDragSnapshot = null
        return
    }

    if (activeBezierAnchor != null || activeBezierHandle != null) {
        activeBezierAnchor = null
        activeBezierHandle = null
        activeBezierHandleStart = null
        val cmd = pending
        if (moved && cmd != null) {
            commit(cmd)
        } else {
            preview = null; gestureState = null
        }
        pending = null; targetAtPress = null; original = null
        return
    }

    if (brushSelecting) {
        brushSelecting = false
        return
    }

    val pendingPick = pendingEditObjectPick
    if (pendingPick != null) {
        pendingEditObjectPick = null
        marquee = emptyList()
        targetAtPress = null
        original = null
        gestureState = null
        if (!moved) {
            applyPendingInEditArtMeshPick(pendingPick)
        }
        endTransformBox()
        return
    }

    if (marquee.isNotEmpty()) { endTransformBox(); return }

    val cmd = pending
    val deferredArgs = pendingLayerArgs; pendingLayerArgs = null
    val layers = pendingLayers ?: deferredArgs?.let { wholeLayerTransform(it.targets, it.worlds, it.movedSets) }
    pendingLayers = null
    if (moved && layers != null) commitLayerTransform(layers)
    else if (moved && pendingObjects.isNotEmpty()) { if (!commitBatch(pendingObjects)) preview = null }
    else if (moved && cmd != null) { if (!commitBatch(listOf(cmd))) preview = null }
    else { preview = null; gestureState = null; endTransformBox() }
    pendingObjects = emptyList(); objectTargets = emptyList()
    pending = null; targetAtPress = null; original = null
}

/**
 * Zero-friction double-click handler on the main canvas:
 * - Editing states (Element Focus in DEFORM, or Mesh Topology EDIT mode) when not actively mid-polyline:
 *   double-clicking ANYWHERE on the canvas (on-object, on another object, or on empty space) immediately
 *   exits back to Object Focus (`DEFORM + OBJECT`).
 * - Rig (DEFORM) Object Focus + ArtMesh/Warp -> enter Element Focus on that object in-place (stays in DEFORM
 *   for Keyform editing, NEVER switches to EDIT Rest topology).
 * - SIMULATE / PAINT + another ArtMesh -> switch target in-place (topmost hit only, no cycling);
 *   PAINT / SKELETON + empty canvas -> return to DEFORM Object Focus.
 */
internal fun CanvasEditor.doubleClickImpl(pos: Offset, viewport: CanvasViewport) : Boolean {
    if (!editable || busy || space || viewModel.isSnappingParameters) return false
    if (placement != null || viewModel.swingSession != null) return false
    val midPolyline = drawingPath || draft.isNotEmpty() || knifeDraft.isNotEmpty() ||
        splitDragState != null || splitSession?.drawingCurve == true
    if (midPolyline) return false
    this.viewport = viewport
    dismissPickMenu()

    // Double-clicking the TransformCage pivot anchor resets it back to the cage centroid.
    if (drawsTransformBox) {
        val cage = activeTransformCage()
        if (cage != null && cage.hitTest(pos, viewport, revealedCageAnchors(), includeBody = false) == CageHandle.Anchor) {
            transformCage = cage.copy(anchorWorld = cage.pivotWorld)
            notifyOverlayDraw()
            return true
        }
    }

    // Always use the topmost candidate (never RigCanvasSupport.nextLayer) so double-click NEVER penetrates or cycles.
    val topLayerId = layerCandidates(pos, viewport).firstOrNull()
        ?.takeIf { target(model, it, null)?.kind == "mesh" }

    // Deform brushes in Rig mode (Object or Element Focus): double-clicking another ArtMesh switches target in-place
    // without exiting Element Focus or dropping the brush!
    if (isRigMode && tool in DEFORM_BRUSH_TOOLS && topLayerId != null) {
        val isDifferent = topLayerId != state.selectedLayerId || state.selectedDeformerId != null
        if (isDifferent) {
            deselectSkeleton()
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            objects = setOf(topLayerId)
            selectLayer(topLayerId)
            return true
        }
    }

    if (inElementFocus) {
        return exitElementFocus()
    }
    if (hierarchyMode == EditHierarchyMode.EDIT) {
        setHierarchyMode(EditHierarchyMode.DEFORM)
        return true
    }

    if (tool in CREATION_TOOLS && tool != CanvasTool.GLUE) return false

    if (isRigMode && inObjectFocus) {
        val badgeId = deformerHitAt(pos, viewport)
        if (badgeId != null && target(model, null, badgeId)?.kind == "warp") {
            deselectSkeleton()
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            applyObjectPick(HierarchyPick(deformerId = badgeId), null)
            return enterElementFocus()
        }
        val current = target()
        if (current?.kind == "warp") {
            val frame = transformFrame(viewport)
            val insideWarp = frame != null && transformHandleAt(pos, frame) != BoundingHandle.NONE
            if (insideWarp) {
                selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
                return enterElementFocus()
            }
        }
        if (topLayerId != null) {
            deselectSkeleton()
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            objects = setOf(topLayerId)
            selectLayer(topLayerId)
            return enterElementFocus()
        }
        return false
    }

    val inInPlaceSwitchMode = hierarchyMode == EditHierarchyMode.SIMULATE ||
        hierarchyMode == EditHierarchyMode.PAINT

    if (inInPlaceSwitchMode && topLayerId != null) {
        val isDifferentTarget = topLayerId != state.selectedLayerId || state.selectedDeformerId != null
        if (isDifferentTarget) {
            deselectSkeleton()
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            objects = setOf(topLayerId)
            selectLayer(topLayerId)
            if (hierarchyMode == EditHierarchyMode.PAINT) {
                ensurePaintSession(topLayerId)
            }
            return true
        }
        return false
    }

    if (topLayerId == null && (hierarchyMode == EditHierarchyMode.PAINT || hierarchyMode == EditHierarchyMode.SKELETON)) {
        if (hierarchyMode == EditHierarchyMode.SKELETON && objectModeBoneHit(pos, viewport) != null) {
            return false
        }
        setHierarchyMode(EditHierarchyMode.DEFORM)
        return true
    }
    return false
}

internal fun CanvasEditor.finishSelectionImpl(viewport: CanvasViewport) {
    val pendingPick = pendingEditObjectPick
    if (pendingPick != null) {
        pendingEditObjectPick = null
        marquee = emptyList()
        targetAtPress = null
        original = null
        gestureState = null
        if (!moved) applyPendingInEditArtMeshPick(pendingPick)
        return
    }
    if (marquee.isEmpty()) return
    // Object marquee picks on press, so a marquee that never moved — a click, jitter included — is
    // already resolved and must not be re-derived here. Re-deriving it from a zero-area polygon
    // finds nothing and would blank the very selection the press just made, deformers especially,
    // which the marquee has no way to express at all.
    val pickingObjects = objectMarquee
    objectMarquee = false
    if (pickingObjects && !moved) {
        pressedObject = null; marquee = emptyList(); original = null; gestureState = null; return
    }
    val polygon = if (selectionStyle == SelectionStyle.LASSO) marquee else listOf(marquee.first(), Offset(marquee.last().x, marquee.first().y), marquee.last(), Offset(marquee.first().x, marquee.last().y))
    if (pickingObjects) {
        val isLasso = selectionStyle == SelectionStyle.LASSO
        val found = state.effectiveVisibleLayerIds.filter { id ->
            target(model, id, null)?.let { item ->
                meshIntersectsMarquee(screen(item.geometry.points, item, viewport), polygon, isLasso)
            } == true
        }.toSet()
        objects = when {
            subtractive -> objects - found
            additive -> objects + found
            found.isEmpty() && pressedObject != null -> objects
            else -> found
        }
        if (objects.isEmpty()) selectLayer(null) else selectLayer(objects.lastOrNull())
        pressedObject = null; marquee = emptyList(); original = null; gestureState = null; return
    }
    if (editsMeshes()) {
        val found = editVerticesWhere(viewport) { insidePolygon(it, polygon) }
        selection = mergedSelection(found, add = additive, subtract = subtractive)
        selectedEdges = emptySet(); selectedFaces = emptySet()
        pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
        return
    }
    if (isRigMode && state.selectedDeformerId == null && objects.size > 1 && elementMode == 0 && target()?.kind == "mesh") {
        val found = deformBrushTargets(model).associate { mt ->
            val pts = screen(mt.geometry.points, mt, viewport)
            mt.id to pts.indices.filterTo(LinkedHashSet()) { insidePolygon(pts[it], polygon) }
        }.filterValues { it.isNotEmpty() }
        selection = mergedSelection(found, add = additive, subtract = subtractive)
        selectedEdges = emptySet(); selectedFaces = emptySet()
        if (selection.values.any { it.isNotEmpty() } && !inElementFocus) {
            enterElementFocus()
        }
        pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
        return
    }
    val t = targetAtPress ?: target() ?: run {
        pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null; return
    }
    val found = screen(t.geometry.points, t, viewport).mapIndexedNotNull { i, p -> if (insidePolygon(p, polygon)) i else null }.toSet()
    vertices = when { subtractive -> vertices - found; additive -> vertices + found; else -> found }
    if (isRigMode && vertices.isNotEmpty() && !inElementFocus) {
        enterElementFocus()
    }
    selectedEdges = if (elementMode == 1) MeshTopology.edgesWithBothEndpointsSelected(t.indices, vertices) else emptySet()
    selectedFaces = if (elementMode == 2) MeshTopology.facesWithAllVerticesSelected(t.indices, vertices).mapTo(LinkedHashSet()) { it.triangleIndex } else emptySet()
    pressedObject = null; marquee = emptyList(); targetAtPress = null; original = null; gestureState = null
}
