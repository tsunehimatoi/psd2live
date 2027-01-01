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

/**
 * Runs standard Object Focus selection/marquee logic (pick topmost object/deformer, Shift+click
 * multi-select, Alt+click subtract, or empty-space deselect + marquee) when an edit-required tool
 * is used outside Element/Edit state or without a valid target.
 */
internal fun CanvasEditor.pressFallbackObjectSelection(
    pos: Offset,
    viewport: CanvasViewport,
    shift: Boolean,
    alt: Boolean,
    ctrl: Boolean,
    style: SelectionStyle = SelectionStyle.BOX,
) : Boolean {
    selectionStyle = style
    val pick = objectPick(pos, viewport, ctrl)
    pressedObject = pick?.layerId
    if (pick != null || (!shift && !alt)) deselectSkeleton()
    if (pick != null) {
        selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
        applyObjectPick(pick, when { alt -> false; shift -> true; else -> null })
    } else if (!shift && !alt) {
        selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
        objects = emptySet()
        selectLayer(null)
        selectDeformer(null)
    }
    objectMarquee = true
    marquee = listOf(pos, pos)
    dragging = true
    return true
}

internal fun CanvasEditor.pressImpl(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) : Boolean {
    flushPendingHover()
    dismissPickMenu()
    springLatch.markUsed()
    if (adjustingBrush) endBrushAdjust(cancel = false)
    if (!editable) return true
    if (space) return false
    if (viewModel.isSnappingParameters) return true
    this.viewport = viewport
    error = null; gestureState = viewModel.currentWorkspaceState(); start = pos; previous = pos; dragStartPos = pos; snapAnchor = null
    moved = false; additive = shift; subtractive = alt; pressedObject = null; objectMarquee = false
    pendingEditObjectPick = null; pendingBrushObjectPick = null; pendingBrushUsesEditMeshes = false
    ctrlAtPress = ctrl

    // Place-then-confirm sessions own the canvas until Confirm/Esc (Warp / Rotation / Layer).
    val activePlacement = placement
    if (activePlacement != null && activePlacement.kind != CreatePlacementKind.PATH) {
        val handle = hitPlacementHandle(pos, viewport)
        if (handle != PlacementHandle.NONE) {
            placementHandle = handle
            placementDragStart = pos
            placementDragSnapshot = activePlacement.copy()
            dragging = true
        }
        return true
    }

    // A swing session owns the canvas until Apply/Esc: a press off its handles does nothing, so a
    // near miss cannot select or drag another object. More targets are registered from the tree.
    val swing = viewModel.swingSession
    if (swing != null) {
        val handle = if (swing.busy) null else hitSwingHandle(pos, viewport)
        if (handle != null) {
            if (handle.name.startsWith("PIVOT")) dragSwing(handle, pos, viewport)
            else { swingHandle = handle; dragging = true }
        }
        return true
    }

    // The interior tool's handles and guides own its presses, and a press on its mesh or empty canvas starts a fold
    // line. A press on another object picks it, as object mode does, so the handles move to it.
    // The feature tool's handles own their presses; a press elsewhere does nothing.
    if (tool == CanvasTool.FEATURE) {
        if (featureTool.press(pos, viewport, alt)) {
            dragging = featureTool.dragging
            return true
        }
        val pick = objectPick(pos, viewport, ctrl = false)
        if (pick != null) {
            deselectSkeleton()
            applyObjectPick(pick, null)
        }
        return true
    }
    if (tool == CanvasTool.SIM_OBSTACLE) {
        dragging = simObstacleTool.press(pos, viewport, shift, alt) && simObstacleTool.dragging
        return true
    }
    if (tool == CanvasTool.SIM_COLLISION_PAINT) {
        dragging = simCollisionPaintTool.press(pos, viewport, alt) && simCollisionPaintTool.dragging
        return true
    }
    if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
        dragging = simTextureDirectionTool.press(pos, viewport, alt) && simTextureDirectionTool.dragging
        return true
    }
    if (tool == CanvasTool.INTERIOR) {
        if (interiorTool.press(pos, viewport, ctrl, alt)) {
            dragging = interiorTool.dragging
            return true
        }
        val pick = objectPick(pos, viewport, ctrl = false)
        if (pick == null) { error = interiorTool.missing(); return true }
        deselectSkeleton()
        applyObjectPick(pick, null)
        return true
    }
    // 0. The pose tool turns bones; a press off every bone does nothing, so a stray click cannot
    //    select or move points while the tool is armed.
    if (alt && inlinePoseAvailable() && beginPose(pos, viewport)) { dragging = true; return true }
    if (posing()) {
        if (beginPose(pos, viewport)) dragging = true
        return true
    }

    // 0. Paint Mode (L1 raster paint engine). Paint has no select/transform tool — anything else
    //    that somehow stays armed is a no-op rather than falling into point-edit gestures.
    if (hierarchyMode == EditHierarchyMode.PAINT) {
        if (tool !in PAINT_TOOLS || paintWorking) return true
        val layerId = paintSession?.layerId ?: state.selectedLayerId ?: targetLayerId(paintTarget()) ?: return true
        val session = ensurePaintSession(layerId) ?: return true
        val t = target(layerId = layerId, deformerId = null) ?: paintTarget()

        targetAtPress = t
        original = model
        dragging = true
        isPainting = true
        paintStrokeStart = pos
        paintStrokeCurrent = pos
        lastPaintPoint = pos

        val canvasPos = screenToCanvasPixel(pos, viewport)
        // Set on every press, so a pick whose release never arrived cannot turn the next stroke into one.
        isSampling = false

        when {
            // Picking a colour rather than drawing one: the eyedropper's own gesture, and what Alt
            // does to every paint tool. The pick follows the pointer for as long as the button is
            // down, so a colour can be scrubbed for instead of guessed at in one click.
            tool == CanvasTool.PAINT_TRANSFORM -> pressPaintTransform(pos, viewport)
            tool == CanvasTool.PAINT_EYEDROPPER || (alt && tool != CanvasTool.PAINT_SELECT) -> {
                isSampling = true
                // Alt means two different things here, as it does in Photoshop: on the eyedropper it
                // fills in the secondary colour, while Alt over any other tool is the eyedropper
                // itself, and that one picks into the foreground.
                samplingSecondary = alt && tool == CanvasTool.PAINT_EYEDROPPER
                pickColorAt(pos, viewport, secondary = samplingSecondary)
            }
            tool == CanvasTool.PAINT_BUCKET -> {
                if (canvasPos != null) {
                    val color = paintColor; val tolerance = paintTolerance; val name = tr("editor.paint.strokeFill")
                    val contiguous = paintContiguous; val lockAlpha = paintLockAlpha
                    paintInBackground { session.bucket(canvasPos.first, canvasPos.second, color, tolerance, name, contiguous, lockAlpha) }
                }
                isPainting = false
                dragging = false
            }
            tool in PAINT_BRUSH_TOOLS -> {
                // The tip paints as the pointer moves, the way every paint program does: what the
                // canvas shows is the mark itself, not a stroke standing in for it. The bitmap is
                // republished on the press whatever the throttle says: the first touch of a stroke
                // is the one the user is watching for.
                session.beginStroke()
                lastPaintBitmapAt = 0L
                paintStabilizerInHand = io.github.psd2live.core.PaintStabilizer(paintStabilizer).also { it.add(pos.x, pos.y) }
                // Shift + click goes on in a straight line from where the last stroke ended, as in Photoshop.
                val lineFrom = paintLastEnd.takeIf { shift }
                if (lineFrom != null) paintCanvasSegment(lineFrom, canvasPoint(pos, viewport), erase = tool == CanvasTool.PAINT_ERASER)
                else applyLiveSegment(pos, pos, erase = tool == CanvasTool.PAINT_ERASER)
            }
            tool == CanvasTool.PAINT_SELECT -> pressPaintSelect(pos, viewport, shift, alt)
            else -> {
                // The shape tool: the live gesture is previewed on the overlay and lands on release,
                // because a shape is committed when its second corner is.
            }
        }
        return true
    }

    // Creation: place-then-confirm ghost already handled above; path points still start here.
    if (tool in setOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION) && placement != null) {
        return true
    }
    if (tool in setOf(CanvasTool.CREATE_WARP, CanvasTool.CREATE_ROTATION, CanvasTool.CREATE_DEFORM_PATH) &&
        target()?.kind != "mesh" && placement == null) {
        return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
    }
    if (tool in WEIGHT_TOOLS) {
        if (hierarchyMode != EditHierarchyMode.SIMULATE || editMeshTargets().isEmpty()) {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        return beginWeightTool(pos, viewport, shift, alt, ctrl)
    }
    if (tool == CanvasTool.GLUE) {
        if (glueMeshPair() == null) {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        // A weld is made where the meshes rest, as Cubism's glue: the pose goes back to its defaults first, so the
        // stroke picks the vertices it welds. Weights and ungluing change only pairs and work at any pose.
        val welds = glueSubTool == GlueSubTool.REMERGE || glueSubTool == GlueSubTool.BRUSH && !alt
        if (welds && viewModel.snapPoseToDefaults { press(pos, viewport, shift, alt, ctrl) }) return true
        glueErasing = alt
        glueStrokeA = emptySet()
        glueStrokeB = emptySet()
        glueStroking = true
        dragging = true
        accumulateGlueHits(pos, pos, viewport)
        return true
    }
    if (tool == CanvasTool.CREATE_DEFORM_PATH) {
        val t = target()
        if (t != null && t.kind == "mesh") {
            if (drawingPath) {
                // Every point is read through the target the path started on, which is what it binds to.
                val input = pathInput
                val point = local(pos, input?.frame ?: t, viewport, draft.lastOrNull() ?: (0.5f to 0.5f))
                if (input == null) pathInput = startInput(t.id, t, draft + point) else if (!input.append(point)) return true
                draft = draft + point
                return true
            }
            if (beginPathInteraction(pos, t, viewport, ctrl)) return true
            activePath = null
            pathPoint = -1
            drawingPath = true
            draftPathId = null
            draft = listOf(local(pos, t, viewport))
            pathInput = startInput(t.id, t, draft)
            return true
        }
        return true
    }

    // 1b. The point tool's line is a click gesture, not a drag: each press drops one anchor and the polyline
    //     is committed with Enter. It never sets `dragging`, so no stray move can commit anything.
    if (knifing) {
        val t = target()
        if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        if (t.id != knifeDrawableId) {
            knifeDraft = emptyList(); knifeInput = null
            knifeDrawableId = t.id
        }
        // Later clicks snap to the mesh the first one did, so every vertex index names the same mesh.
        val input = knifeInput
        val anchor = knifeAnchor(pos, input?.frame ?: t, viewport, shift)
        if (anchor != knifeDraft.lastOrNull()) {
            if (input == null) knifeInput = startInput(t.id, t, listOf(anchor)) else if (!input.append(anchor)) return true
            knifeDraft = knifeDraft + anchor
        }
        return true
    }

    // 1c. Pure Add Vertex & Connect Edge tool.
    if (pointing) {
        val t = target()
        if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        if (editable) pressMeshPoint(pos, t, viewport, shift, alt, ctrl)
        return true
    }

    // 1c'. Dedicated Mesh Delete / Eraser tool.
    if (tool == CanvasTool.MESH_DELETE) {
        val t = target()
        if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        if (editable) pressMeshDelete(pos, t, viewport)
        return true
    }

    // 1d. PS-pen-style ArtMesh Bezier split session.
    if (tool == CanvasTool.ARTMESH_SPLIT) {
        if (hierarchyMode != EditHierarchyMode.EDIT || target()?.kind != "mesh") {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        if (editable) pressArtMeshSplit(pos, viewport, shift, alt)
        return true
    }

    // 2. Level 2 Bezier Deformer in Element Focus (DEFORM mode) — fresh hit-test at press position.
    if (inElementFocus && 2 in editLevels) {
        val t = target()
        if (t != null && t.kind == "warp") {
            val (hitHandle, hitAnchor) = hitTestBezier(pos, t, viewport)
            if (hitHandle != null || hitAnchor != null) {
                hoveredBezierHandle = hitHandle
                hoveredBezierAnchor = hitAnchor
                if (snapDeformationToKeys && snapEditToNearestKeys(t.kind, t.id) { press(pos, viewport, shift, alt, ctrl) }) return true
                if (hitHandle != null) {
                    selectedBezierAnchor = hitHandle.first to hitHandle.second
                    stickyBezierHoverAnchor = hitHandle.first to hitHandle.second
                    activeBezierHandle = hitHandle
                    activeBezierHandleStart = bezierState?.handles?.get(hitHandle)?.let { screen(floatArrayOf(it.x, it.y), t, viewport)[0] }
                    targetAtPress = t
                    original = model
                    dragging = true
                    return true
                }
                if (hitAnchor != null) {
                    selectedBezierAnchor = hitAnchor
                    stickyBezierHoverAnchor = hitAnchor
                    activeBezierAnchor = hitAnchor
                    targetAtPress = t
                    original = model
                    dragging = true
                    return true
                }
            } else {
                selectedBezierAnchor = null
                stickyBezierHoverAnchor = null
                hoveredBezierAnchor = null
                hoveredBezierHandle = null
            }
        }
    }
    // Warp Level 2 + Level 1 coexistence: activating/using deform brushes or vertex marquee on a Level-2-only
    // Warp automatically enables Level 1 instead of silently no-oping.
    if (isRigMode && target()?.kind == "warp" && 1 !in editLevels &&
        (tool in DEFORM_BRUSH_TOOLS || tool == CanvasTool.LASSO_SELECT || tool == CanvasTool.BRUSH_SELECT)
    ) {
        switchEditLevels(editLevels + 1)
    }

    // 2b. A visible deformer badge/outline picks the deformer it belongs to in Object Focus (never jumps objects in Element Focus).
    if (tool in SELECTION_TOOLS && !inElementFocus && !(ctrl && isRigMode) && !(alt && inObjectFocus) && editMeshTargets().size < 2) {
        deformerHitAt(pos, viewport)?.let { id ->
            deselectSkeleton()
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
            applyObjectPick(HierarchyPick(deformerId = id), if (shift) true else null)
            return true
        }
    }

    // 2c. The subdivide brush. It takes every edge whose two ends fall inside the radius, which is
    //     the same rule the panel button uses, so the two entry points cannot disagree. The mesh is
    //     frozen for the whole stroke - re-splitting an already-split edge would split the halves
    //     again - so the drag only accumulates a vertex set and the op runs once on release.
    if (tool == CanvasTool.SUBDIVIDE) {
        val t = target()
        if (hierarchyMode != EditHierarchyMode.EDIT || t == null || t.kind != "mesh") {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        targetAtPress = t; original = model; dragging = true; subdividing = true
        subdivideEdges = edgesWithin(pos, pos, t, viewport)
        return true
    }

    // 3. Brush Select
    if (tool == CanvasTool.BRUSH_SELECT) {
        if ((!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT) || (target() == null && !editsMeshes())) {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
        brushSelecting = true
        dragging = true
        val t = target()
        if (editsMeshes()) {
            val r = (radius * viewport.scale).toFloat()
            selection = mergedSelection(editVerticesWhere(viewport) { (it - pos).getDistance() <= r }, add = !alt, subtract = alt)
        } else if (isRigMode && state.selectedDeformerId == null && objects.size > 1 && elementMode == 0 && t?.kind == "mesh") {
            val r = (radius * viewport.scale).toFloat()
            val multiTargets = deformBrushTargets(model)
            val found = multiTargets.associate { mt ->
                val pts = screen(mt.geometry.points, mt, viewport)
                mt.id to pts.indices.filterTo(LinkedHashSet()) { (pts[it] - pos).getDistance() <= r }
            }.filterValues { it.isNotEmpty() }
            selection = mergedSelection(found, add = !alt, subtract = alt)
            if (selection.values.any { it.isNotEmpty() } && !inElementFocus) {
                enterElementFocus()
            }
        } else if (t != null) {
            val points = screen(t.geometry.points, t, viewport)
            val r = (radius * viewport.scale).toFloat()
            val hits = points.indices.filter { (points[it] - pos).getDistance() <= r }.toSet()
            vertices = if (alt) vertices - hits else vertices + hits
            if (isRigMode && vertices.isNotEmpty() && !inElementFocus) {
                enterElementFocus()
            }
        }
        return true
    }

    // 4. Lasso Select. Box selection is not a tool of its own: a drag on canvas that finds nothing
    //    to pick *is* a box marquee, so SELECT starts one further down instead.
    if (tool == CanvasTool.LASSO_SELECT) {
        if ((!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT) || (target() == null && !editsMeshes())) {
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl, style = SelectionStyle.LASSO)
        }
        selectionStyle = SelectionStyle.LASSO
        marquee = listOf(pos, pos)
        dragging = true
        return true
    }

    // Path handles: EDIT rebinds, Element Focus DEFORM deforms — skipped in Object Focus so whole-object TransformBox is never stolen.
    if ((inElementFocus || hierarchyMode == EditHierarchyMode.EDIT) && tool !in DEFORM_BRUSH_TOOLS) {
        val pathTarget = target()?.takeIf { it.kind == "mesh" && paths().isNotEmpty() }
        if (pathTarget != null) {
            if (isRigMode && snapDeformationToKeys) {
                if (snapEditToNearestKeys(pathTarget.kind, pathTarget.id) {
                    press(pos, viewport, shift, alt, ctrl)
                }) return true
            }
            if (beginPathInteraction(pos, pathTarget, viewport, ctrl)) return true
        }
    }

    val selects = tool == CanvasTool.SELECT || tool == CanvasTool.TRANSFORM

    // Pre-probe active TransformCage handle so only handles that actually consume each modifier
    // (Ctrl+Edge shear, Alt+Edge symmetric scale, Alt+Tangent cusp break) take priority over Object Focus picking.
    val activeCageAtPress = if (selects && drawsTransformBox) activeTransformCage() else null
    val cageHitAtPress = activeCageAtPress?.hitTest(pos, viewport, revealedCageAnchors(), includeBody = true) ?: CageHandle.None
    val cageOwnsAlt = cageHitAtPress is CageHandle.Edge || cageHitAtPress is CageHandle.BezierTangent
    val cageOwnsCtrl = cageHitAtPress is CageHandle.Edge

    // Explicit Overlap Picking in Object Focus (yields only to TransformCage handles that consume Alt/Ctrl):
    // - Alt + Primary Click over overlapping ArtMeshes/deformers opens the lightweight floating Pick Menu.
    //   On empty canvas, Alt + Drag falls through to subtractive object marquee!
    // - Ctrl + Primary Click penetrates TransformBox/parents directly to ArtMeshes and steps through overlapping candidates.
    if (inObjectFocus && selects && !cageOwnsAlt && alt && !shift && !ctrl) {
        if (openPickMenuAt(pos, viewport)) return true
    }
    if (inObjectFocus && selects && !cageOwnsCtrl && ctrl && !shift && !alt) {
        ctrlPenetratePick(pos, viewport)
        return true
    }

    // Unified Arrow / Transform tool: whenever TransformBox is visible, its unified TransformCage handles
    // (whole-box move/rotate, single-edge translate/scale/shear, and live Bezier anchors/tangents) or rigid
    // TransformBox (for Rotation Deformers) are directly draggable.
    if (selects && drawsTransformBox) {
        val cage = activeCageAtPress
        if (cage != null) {
            val hit = cageHitAtPress
            if (hit != CageHandle.None) {
                val elementVertexOverride = !inObjectFocus && (shift || alt) && target()?.let { t ->
                    screen(t.geometry.points, t, viewport).any { (it - pos).getDistance() < 10f }
                } == true
                val objectAnchorOverride = inObjectFocus && hit == CageHandle.Anchor && (shift || alt || ctrl)
                if (!elementVertexOverride && !objectAnchorOverride) {
                    if (hit == CageHandle.Anchor) {
                        activeCageHandle = CageHandle.Anchor
                        cageAtPress = cage
                        transformCage = cage
                        cageAnchorDragging = true
                        dragging = true
                        return true
                    }
                    val bodyPassThrough = hit == CageHandle.Body && (shift || alt || ctrl)
                    val hitUsesShift = hit == CageHandle.Rotate || hit is CageHandle.Edge ||
                        (hit is CageHandle.BezierAnchor && cage.isCorner(hit.row, hit.col))
                    val pickedLayerForShift = if (inObjectFocus && shift && !alt && !ctrl) {
                        objectPick(pos, viewport, ctrl = false)?.layerId
                    } else null
                    val objectShiftPickPassThrough = pickedLayerForShift != null &&
                        (!hitUsesShift || pickedLayerForShift !in objects || objects.size > 1)
                    if (!bodyPassThrough && !objectShiftPickPassThrough) {
                        val source = editSource ?: return true
                        val targets = transformTargets(source)
                        if (targets.isNotEmpty()) {
                            if (isRigMode && snapDeformationToKeys &&
                                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                    press(pos, viewport, shift, alt, ctrl)
                                }) return true
                            beginCageDrag(source, targets, cage, hit, pos, viewport)
                            return true
                        }
                    }
                }
            }
        } else {
            val frame = transformFrame(viewport)
            val handle = frame?.let { transformHandleAt(pos, it) } ?: BoundingHandle.NONE
            if (handle != BoundingHandle.NONE) {
                val elementVertexOverride = !inObjectFocus && (shift || alt) && target()?.let { t ->
                    screen(t.geometry.points, t, viewport).any { (it - pos).getDistance() < 10f }
                } == true
                val objectAnchorOverride = inObjectFocus && handle == BoundingHandle.ANCHOR && (shift || alt || ctrl)
                if (!elementVertexOverride && !objectAnchorOverride) {
                    if (handle == BoundingHandle.ANCHOR) {
                        activeHandle = handle
                        anchorDragging = true
                        dragging = true
                        return true
                    }
                    val bodyPassThrough = handle == BoundingHandle.BODY && (shift || alt || ctrl)
                    val objectShiftPickPassThrough = inObjectFocus && shift && !alt && !ctrl &&
                        objectPick(pos, viewport, ctrl = false)?.layerId != null
                    if (!bodyPassThrough && !objectShiftPickPassThrough) {
                        val source = editSource ?: return true
                        val targets = transformTargets(source)
                        if (targets.isNotEmpty()) {
                            if (isRigMode && snapDeformationToKeys &&
                                snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                    press(pos, viewport, shift, alt, ctrl)
                                }) return true
                            beginTransformDrag(source, targets, handle, frame, viewport)
                            return true
                        }
                    }
                }
            }
        }
    }

    // Object Focus object pick & marquee: clicks outside TransformBox (or Shift on body) pick the topmost
    // object/deformer in 1 click, or deselect/marquee on empty space. When TransformBox is hidden (Photoshop
    // "Show Transform Controls" off), dragging directly on the already-selected object's body still moves it.
    if (inObjectFocus && selects) {
        val activeTarget = target()
        val hitsDirectPoint = activeTarget?.kind == "rotation" &&
            screen(activeTarget.geometry.points, activeTarget, viewport).any { (it - pos).getDistance() < 10f }
        if (!hitsDirectPoint) {
            if (!showTransformControls && !shift && !alt && !ctrl && selectionHasExtent) {
                val pick = objectPick(pos, viewport, ctrl = false)
                val hitSelected = pick != null && (
                    (pick.layerId != null && pick.layerId in objects && state.selectedDeformerId == null) ||
                        (pick.deformerId != null && pick.deformerId == state.selectedDeformerId)
                    )
                if (hitSelected) {
                    val source = editSource ?: return true
                    val targets = transformTargets(source)
                    val frame = transformFrame(viewport)
                    if (targets.isNotEmpty() && frame != null) {
                        if (isRigMode && snapDeformationToKeys &&
                            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                                press(pos, viewport, shift, alt, ctrl)
                            }) return true
                        beginTransformDrag(source, targets, BoundingHandle.BODY, frame, viewport)
                        return true
                    }
                }
            }
            return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
        }
    }

    if (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN) {
        clearPathPointSelection()
        return pressInflatePin(pos, viewport, shift, alt, ctrl)
    }

    if (editsMeshes() && (selects || tool in DEFORM_BRUSH_TOOLS)) {
        clearPathPointSelection()
        return pressEditMeshes(pos, viewport, shift, alt, ctrl)
    }

    val editTarget = target() ?: return pressFallbackObjectSelection(pos, viewport, shift, alt, ctrl)
    // Mesh / topology gestures are separate from path handles — drop any lingering path-point grab.
    clearPathPointSelection()
    val brush = tool in DEFORM_BRUSH_TOOLS
    if (brush) {
        val brushPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
        if (brushPick != null) {
            pendingBrushObjectPick = brushPick
            pendingBrushUsesEditMeshes = false
            targetAtPress = editTarget
            original = model
            dragging = true
            shrinkAtPress = inflateInvert xor alt
            activeBrushCenter = pos
            return true
        }
        val brushTargets = deformBrushTargets(model).ifEmpty { listOf(editTarget) }
        if (isRigMode && snapDeformationToKeys) {
            if (snapEditTargetsToNearestKeys(brushTargets.map { it.kind to it.id }) {
                press(pos, viewport, shift, alt, ctrl)
            }) return true
        }
        targetAtPress = brushTargets.first(); original = model; dragging = true
        shrinkAtPress = inflateInvert xor alt
        if (brushTargets.size == 1 && brushTargets[0].kind == "rotation") {
            dragging = false; error = io.github.psd2live.i18n.tr("editor.rotationBrush"); return true
        }
        try { beginDeformStroke(pos, viewport, model, brushTargets, brushTargets.size > 1) }
        catch (failure: Exception) {
            endMeshStroke(); dragging = false; preview = null; gestureState = null
            targetAtPress = null; original = null; error = failure.message
        }
        return true
    }
    if (isRigMode && selects && snapDeformationToKeys) {
        if (snapEditToNearestKeys(editTarget.kind, editTarget.id) {
            press(pos, viewport, shift, alt, ctrl)
        }) return true
    }
    targetAtPress = editTarget; original = model; dragging = true
    val points = screen(editTarget.geometry.points, editTarget, viewport)

    var picked = points.indices.filter { (points[it] - pos).getDistance() < 10f }.minByOrNull { (points[it] - pos).getDistance() }?.let { setOf(it) }.orEmpty()
    var pickedEdge: MeshElement.Edge? = null
    var pickedFace: Int? = null
    if (pointElementModes() && editTarget.kind == "mesh") {
        when (elementMode) {
            1 -> {
                pickedEdge = MeshTopology.uniqueEdges(editTarget.indices).minByOrNull { edge -> distanceToSegment(pos, points[edge.endpointLow], points[edge.endpointHigh]) }
                    ?.takeIf { distanceToSegment(pos, points[it.endpointLow], points[it.endpointHigh]) < 8f }
                picked = pickedEdge?.let { setOf(it.endpointLow, it.endpointHigh) }.orEmpty()
            }
            2 -> {
                pickedFace = (0 until editTarget.indices.size / 3).firstOrNull { face ->
                    insidePolygon(pos, (0..2).map { points[editTarget.indices[face * 3 + it]] })
                }
                picked = pickedFace?.let { MeshTopology.verticesOfTriangle(editTarget.indices, it) }.orEmpty()
            }
        }
    }

    var toggledOff = false
    if (picked.isNotEmpty()) {
        if (pickedEdge != null) {
            toggledOff = shift && pickedEdge in selectedEdges
            selectedEdges = when { alt || toggledOff -> selectedEdges - pickedEdge; shift -> selectedEdges + pickedEdge; else -> setOf(pickedEdge) }
            vertices = selectedEdges.flatMapTo(LinkedHashSet()) { listOf(it.endpointLow, it.endpointHigh) }
        } else if (pickedFace != null) {
            toggledOff = shift && pickedFace in selectedFaces
            selectedFaces = when { alt || toggledOff -> selectedFaces - pickedFace; shift -> selectedFaces + pickedFace; else -> setOf(pickedFace) }
            vertices = selectedFaces.flatMapTo(LinkedHashSet()) { MeshTopology.verticesOfTriangle(editTarget.indices, it) }
        } else {
            toggledOff = shift && picked.all { it in vertices }
            vertices = when {
                alt || toggledOff -> vertices - picked
                shift -> vertices + picked
                picked.all { it in vertices } -> vertices
                else -> picked
            }
        }
    } else {
        val pendingPick = resolvePendingInEditArtMeshPick(pos, viewport, shift, alt, ctrl)
        pendingEditObjectPick = pendingPick
        marquee = listOf(pos, pos)
        if (pendingPick == null && !shift && !alt) {
            selection = emptyMap(); selectedEdges = emptySet(); selectedFaces = emptySet()
        }
    }
    if (editTarget.kind == "rotation") vertices = if (picked == setOf(1)) setOf(1) else setOf(0, 1)
    if ((alt || toggledOff) && picked.isNotEmpty() && editTarget.kind != "rotation") dragging = false
    // Edge and face picks on a rest mesh drag through the transform gesture too, which is what moves
    // the glued partners of the vertices they cover instead of tearing them off.
    if (selects && picked.isNotEmpty() && !alt && editsMeshGeometry()) {
        val source = editSource ?: return true
        beginTransformDrag(source, transformTargets(source), BoundingHandle.BODY, transformFrame(viewport), viewport)
    }
    return true
}

/**
 * A press of the select tool or a deform brush while Edit holds its mesh set. Points of every edited
 * mesh are picked alike, and a glued point is always picked, framed and moved as one.
 */
internal fun CanvasEditor.pressEditMeshes(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean = false) : Boolean {
    val source = editSource ?: return true
    if (tool in DEFORM_BRUSH_TOOLS) {
        val brushPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
        if (brushPick != null) {
            pendingBrushObjectPick = brushPick
            pendingBrushUsesEditMeshes = true
            original = source
            dragging = true
            shrinkAtPress = inflateInvert xor alt
            activeBrushCenter = pos
            return true
        }
        val targets = editMeshTargets(source)
        if (isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                press(pos, viewport, shift, alt, ctrl)
            }
        ) return true
        shrinkAtPress = inflateInvert xor alt
        try { beginMeshStroke(pos, viewport, source) } catch (failure: Exception) {
            endMeshStroke(); dragging = false; preview = null; gestureState = null
            targetAtPress = null; original = null; error = failure.message
        }
        return true
    }
    val picked = pickEditVertex(pos, viewport)
    val pickedSelected = picked != null &&
        weldGroups().members(picked).all { it.index in selection[it.mesh].orEmpty() }
    if (pickedSelected && !shift && !alt) {
        val targets = transformTargets(source)
        if (isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                press(pos, viewport, shift, alt, ctrl)
            }
        ) return true
        beginTransformDrag(source, targets, BoundingHandle.BODY, selectionFrame(viewport), viewport)
        return true
    }
    if (picked == null) {
        val pendingPick = resolvePendingInEditArtMeshPick(pos, viewport, shift, alt, ctrl)
        pendingEditObjectPick = pendingPick
        marquee = listOf(pos, pos)
        if (pendingPick == null && !shift && !alt) selection = emptyMap()
        original = model
        dragging = true
        return true
    }
    selection = mergedSelection(mapOf(picked.mesh to setOf(picked.index)), add = shift, subtract = alt)
    if (alt) return true
    makePrimary(picked.mesh)
    val targets = transformTargets(source)
    if (isRigMode && snapDeformationToKeys &&
        snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
            press(pos, viewport, shift, alt, ctrl)
        }
    ) return true
    // A press on a point grabs it straight away, as it does on a single mesh.
    beginTransformDrag(source, targets, BoundingHandle.BODY, selectionFrame(viewport), viewport)
    return true
}
