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

/** The drag's pointer moved so that the grabbed point, not the pointer, meets the line it is drawn to. */
internal fun CanvasEditor.snappedDrag(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) : Offset {
    val snap = snapScreenPoint ?: return pos
    // Only a move snaps: a rotate or scale handle turned by a point's offset would jump in angle or size.
    if (boxDrag && activeHandle != BoundingHandle.NONE && activeHandle != BoundingHandle.BODY) return pos
    val anchor = snapAnchor ?: run {
        val candidates = if (boxDrag) initialScreenPoints.flatMapIndexed { item, points ->
            val indices = dragIndices.getOrElse(item) { points.indices.toSet() }
            points.filterIndexed { i, _ -> i in indices }
        } else screen(t.geometry.points, t, viewport).filterIndexed { i, _ -> i in vertices }
        (candidates.minByOrNull { (it - start).getDistance() } ?: start).also { snapAnchor = it }
    }
    return start + (snap(anchor + (pos - start)) - anchor)
}

/** With [shift], the drag keeps only the larger of its two screen components, as Cubism's Shift drag does. */
internal fun CanvasEditor.straightened(pos: Offset, shift: Boolean) : Offset {
    if (!shift) return pos
    val d = pos - start
    return if (abs(d.x) >= abs(d.y)) Offset(pos.x, start.y) else Offset(start.x, pos.y)
}

/** What the anchor belongs to: a different selection drops it back on the pivot. */
internal fun CanvasEditor.anchorKey() : Any = listOf(objectMode, objects, state.selectedLayerId, state.selectedDeformerId, selection, vertices)

internal fun CanvasEditor.currentAnchor() : Offset? = transformAnchor?.takeIf { it.first == anchorKey() }?.second

/**
 * What a live box drag is doing, for the readout beside the pointer: how far it has turned, how much it has
 * scaled each side by, or how far it has moved in canvas pixels. Null outside a box drag that has moved.
 */
internal fun CanvasEditor.transformReadoutImpl(viewport: CanvasViewport) : String? {
    if (cageDragging && moved) return cageReadout
    if (!boxDrag || !moved || (tool != CanvasTool.TRANSFORM && tool != CanvasTool.SELECT)) return null
    val b0 = initialBounds ?: return null
    val b = currentDragBounds ?: return null
    return when {
        activeHandle == BoundingHandle.ROTATE -> {
            val turned = ((frameAngle - frameAngleAtPress) % 360f + 540f) % 360f - 180f
            String.format(java.util.Locale.ROOT, "%+.1f°", turned)
        }
        activeHandle.scales -> {
            fun percent(now: Float, was: Float) = if (was <= 1e-3f) 100f else now / was * 100f
            String.format(java.util.Locale.ROOT, "%.0f%% × %.0f%%", percent(b.width, b0.width), percent(b.height, b0.height))
        }
        activeHandle == BoundingHandle.BODY -> {
            // The box travels in the frame; turned back out of it, that is the screen move the points made.
            val travel = Offset(b.minX - b0.minX, b.minY - b0.minY).rotateVector(frameAngleAtPress) / viewport.scale.toFloat()
            String.format(java.util.Locale.ROOT, "Δ %.1f, %.1f", travel.x, travel.y)
        }
        else -> null
    }
}

/**
 * The frame the transform box lives in: the box itself, in frame coordinates, and the screen pivot
 * the frame turns about.
 *
 * Everything downstream works in these coordinates, so an oriented box needs no special case — it is
 * always an axis-aligned rectangle in a frame that happens to be turned.
 *
 * Not gated on `dragging`: a transform drag keeps its own box past the mouse-up, until the commit it
 * produced resolves. See endTransformBox.
 */
internal fun CanvasEditor.transformFrameImpl(viewport: CanvasViewport) : TransformFrame? {
    if (tool != CanvasTool.SELECT && tool != CanvasTool.TRANSFORM) return null
    if (hierarchyMode !in setOf(EditHierarchyMode.DEFORM, EditHierarchyMode.SELECT, EditHierarchyMode.EDIT)) return null
    val bounds = currentDragBounds
    if (bounds != null) return TransformFrame(bounds, framePivotAtPress, frameAngle).withAnchor(anchorUvAtPress)
    return selectionFrame(viewport)?.withAnchor(currentAnchor())
}

/**
 * The frame the selected points (or whole selected objects in Rig mode) make, in the tool's own frame orientation.
 *
 * The frame hugs exactly the selected vertices rather than the whole mesh they belong to, which is
 * what lets a box around three points of a cheek read as those three points.
 */
internal fun CanvasEditor.selectionFrame(viewport: CanvasViewport) : TransformFrame? {
    if (objectMode) {
        val targets = transformTargets(model)
        if (targets.isEmpty() || (targets.size == 1 && targets[0].kind == "rotation")) return null
        val points = targets.flatMap { screen(it.geometry.points, it, viewport) }
        return frameOf(points, points.indices.toSet(), frameAngle)
    }
    if (editsMeshes()) {
        // One box around the selected points of every edited mesh. A glued point is one point, so
        // it counts once: a lone glued point has no box, exactly like a lone vertex, instead of a
        // hair-thin box whose scale handles sit on the point and tear its two sides apart.
        val welds = weldGroups()
        val seen = HashSet<MeshVertex>()
        val points = editScreens(viewport).flatMap { (t, screen) ->
            selection[t.id].orEmpty().mapNotNull { index ->
                screen.getOrNull(index)?.takeIf { seen.add(welds.members(MeshVertex(t.id, index)).first()) }
            }
        }
        return frameOf(points, points.indices.toSet(), frameAngle)
    }
    val t = target() ?: return null
    if (t.kind !in POINT_BOX_KINDS) return null
    if (vertices.isEmpty()) return null
    return frameOf(screen(t.geometry.points, t, viewport), vertices, frameAngle)
}

/**
 * The points a transform gesture on [t] moves: the vertex selection for a mesh or a warp lattice,
 * and for a rotation deformer — whose two axis points are the whole deformer — everything.
 *
 * Deliberately *not* "empty selection means everything": an empty selection means nothing to move,
 * not the whole mesh. That fallback would move artwork nobody asked to move.
 */
internal fun CanvasEditor.gestureIndices(t: CanvasTarget) : Set<Int> =
    if (objectMode || t.kind == "rotation") (0 until t.count).toSet()
    else selection[t.id].orEmpty().filter { it in 0 until t.count }.toSet()

/** Whether the current tool, mode, and selection support the unified Transform-Warp Cage (read-only, composition-safe). */
internal fun CanvasEditor.supportsTransformCageImpl(source: PuppetModel?) : Boolean {
    if (!drawsTransformBox || source == null) return false
    val targets = peekTransformTargets(source)
    if (targets.isEmpty()) return false
    if (targets.any { it.kind == "rotation" }) return false
    if (inElementFocus && targets.size == 1 && targets[0].kind == "warp" && 2 in editLevels) return false
    return true
}

internal fun CanvasEditor.fitTransformCage(
    source: PuppetModel,
    targets: List<CanvasTarget>,
    carriedByTarget: Map<String, Set<Int>>,
    divisions: Int,
    keys: Map<String, Map<String, Float>> = targets.associate { t ->
        t.id to canvasDeformationCoordinate(source, t.geometry.axes, pose, deformationParameters)
    },
    wsState: String? = viewModel.currentWorkspaceState(),
) : TransformCage? {
    val targetIds = targets.mapTo(HashSet()) { it.id }
    val worldsByTarget = targets.associate { it.id to it.mapping.localToWorld(it.geometry.points) }
    return TransformCage.fit(
        targetIds = targetIds,
        worldsByTarget = worldsByTarget,
        carriedByTarget = carriedByTarget,
        keys = keys,
        workspaceState = wsState,
        divisions = divisions,
        frameAngleDeg = 0f,
        anchorUv = null,
    )
}

/** Returns the live unified Transform-Warp Cage without mutating Compose snapshot state during draw/composition. */
internal fun CanvasEditor.activeTransformCageImpl(source: PuppetModel?) : TransformCage? {
    if (cageDragging || cageAnchorDragging || cageCommitInFlight) return transformCage
    if (!supportsTransformCage(source) || source == null) return null
    val targets = peekTransformTargets(source)
    val targetIds = targets.mapTo(HashSet()) { it.id }
    val carriedByTarget = targets.associate { it.id to gestureIndices(it) }
    val keys = targets.associate { t ->
        t.id to canvasDeformationCoordinate(source, t.geometry.axes, pose, deformationParameters)
    }
    val wsState = viewModel.currentWorkspaceState()
    val n = transformCageDivisions.coerceIn(1, 4)
    fun matches(c: TransformCage?): Boolean = c != null &&
        c.targetIds == targetIds &&
        c.carriedByTarget == carriedByTarget &&
        c.rows == n &&
        c.cols == n &&
        c.keys == keys &&
        c.workspaceState == wsState
    if (matches(transformCage)) return transformCage
    if (matches(autoFittedCage)) return autoFittedCage
    val fitted = fitTransformCage(source, targets, carriedByTarget, n, keys, wsState)
    autoFittedCage = fitted
    return fitted
}

/** Resets a bent or rotated Transform-Warp Cage back to a fresh upright rectangle without altering geometry. */
internal fun CanvasEditor.resetTransformCageImpl() {
    transformCage = null
    autoFittedCage = null
    selectedCageAnchor = null
    stickyCageAnchorBacking = null
    hoveredCageHandle = CageHandle.None
    frameAngle = 0f
    transformAnchor = null
    notifyOverlayDraw()
}

/** Changes the Bezier subdivision grid (1×1 .. 4×4) and re-fits cleanly around the current geometry. */
internal fun CanvasEditor.changeTransformCageDivisionsImpl(n: Int) {
    val clamped = n.coerceIn(1, 4)
    if (transformCageDivisions == clamped) return
    transformCageDivisions = clamped
    transformCage = null
    autoFittedCage = null
    selectedCageAnchor = null
    stickyCageAnchorBacking = null
    notifyOverlayDraw()
}

/** Anchors whose Bezier tangent diamonds are currently revealed (WYSIWYG for both drawing and hit-testing). */
internal fun CanvasEditor.revealedCageAnchorsImpl(extraSticky: Pair<Int, Int>?) : Set<Pair<Int, Int>> = buildSet {
    selectedCageAnchor?.let(::add)
    (activeCageHandle as? CageHandle.BezierAnchor)?.let { add(it.row to it.col) }
    (activeCageHandle as? CageHandle.BezierTangent)?.let { add(it.row to it.col) }
    (hoveredCageHandleBacking as? CageHandle.BezierAnchor)?.let { add(it.row to it.col) }
    (hoveredCageHandleBacking as? CageHandle.BezierTangent)?.let { add(it.row to it.col) }
    stickyCageAnchorBacking?.let(::add)
    extraSticky?.let(::add)
}

internal fun CanvasEditor.hitTestTransformCage(
    pos: Offset,
    viewport: CanvasViewport,
    cage: TransformCage,
    prevSticky: Pair<Int, Int>?,
    includeBody: Boolean,
) : CageHandle {
    val corridorSticky = prevSticky?.takeIf { cage.isInTangentCorridor(pos, it, viewport) }
    val revealed = revealedCageAnchors(corridorSticky)
    val hit = cage.hitTest(pos, viewport, revealed, includeBody = includeBody)
    stickyCageAnchorBacking = when (hit) {
        is CageHandle.BezierAnchor -> hit.row to hit.col
        is CageHandle.BezierTangent -> hit.row to hit.col
        else -> corridorSticky
    }
    return hit
}

internal fun CanvasEditor.beginCageDrag(
    source: PuppetModel,
    targets: List<CanvasTarget>,
    cage: TransformCage,
    handle: CageHandle,
    pos: Offset,
    viewport: CanvasViewport,
) {
    activeCageHandle = handle
    hoveredCageHandle = handle
    cageAtPress = cage
    transformCage = cage
    cageTargetsAtPress = targets
    cagePressWorlds = targets.associate { it.id to it.mapping.localToWorld(it.geometry.points) }
    cagePendingLayerArgs = null
    cageReadout = null
    cageDragging = true
    dragging = true
    original = source
    targetAtPress = targets.firstOrNull()
    objectTargets = targets
    softWeightsAtPress = if (softSelectionActive()) targets.map { t ->
        val carried = cage.carriedByTarget[t.id].orEmpty()
        softSelectionWeights(screen(t.geometry.points, t, viewport), carried, (softRadius * viewport.scale).toFloat(), brushFalloff)
    } else emptyList()
    if (handle is CageHandle.BezierAnchor) {
        selectedCageAnchor = handle.row to handle.col
        stickyCageAnchorBacking = handle.row to handle.col
    } else if (handle is CageHandle.BezierTangent) {
        selectedCageAnchor = handle.row to handle.col
        stickyCageAnchorBacking = handle.row to handle.col
    } else {
        selectedCageAnchor = null
        stickyCageAnchorBacking = null
    }
    frameAngle = cage.frameAngleDeg
    cursor = pos
}

internal fun CanvasEditor.moveCageDrag(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) {
    val pressCage = cageAtPress ?: return
    val targets = cageTargetsAtPress
    val source = original ?: return
    if (targets.isEmpty()) return
    try {
        val pointer = if (activeCageHandle == CageHandle.Body) snappedDrag(pos, targets.first(), viewport) else pos
        if (shift && activeCageHandle == CageHandle.Body) {
            if (axis == null && (pointer - start).getDistance() > 4f) {
                axis = if (abs(pointer.x - start.x) >= abs(pointer.y - start.y)) "x" else "y"
            }
        } else {
            axis = null
        }
        val outcome = pressCage.applyDrag(activeCageHandle, start, pointer, viewport, axis, shift, alt, ctrl)
        transformCage = outcome.cage
        cageReadout = outcome.readout
        frameAngle = outcome.cage.frameAngleDeg
        val editing = editsMeshGeometry()
        val worlds = ArrayList<FloatArray>(targets.size)
        val movedSets = ArrayList<MutableSet<Int>>(targets.size)
        for (idx in targets.indices) {
            val t = targets[idx]
            val pressWorld = cagePressWorlds[t.id] ?: t.mapping.localToWorld(t.geometry.points)
            val carried = pressCage.carriedByTarget[t.id].orEmpty()
            val nextWorld = pressCage.deformWorldPoints(pressCage, t.id, pressWorld, outcome, viewport)
            val movedVerts = LinkedHashSet(carried)
            softWeightsAtPress.getOrNull(idx)?.let { weights ->
                for (i in 0 until t.count) {
                    val w = weights.getOrElse(i) { 0f }
                    if (i in carried || w <= 0f || i * 2 + 1 >= pressWorld.size) continue
                    val px = pressWorld[i * 2]; val py = pressWorld[i * 2 + 1]
                    val (fx, fy) = pressCage.deformSoftWorldPoint(px, py, outcome, viewport)
                    nextWorld[i * 2] = px + (fx - px) * w
                    nextWorld[i * 2 + 1] = py + (fy - py) * w
                    movedVerts += i
                }
            }
            worlds += nextWorld
            movedSets += movedVerts
        }
        if (editing) keepWeldsTogether(targets, worlds, movedSets)
        val cmds = ArrayList<JsonObject>(targets.size)
        var nextPreview = source
        val effectiveCtrl = ctrl && activeCageHandle !is CageHandle.Edge
        for (idx in targets.indices) {
            val t = targets[idx]
            val localPts = t.mapping.worldToLocal(worlds[idx], t.geometry.points, movedSets[idx])
            cmds += geometryCommand(t, localPts, effectiveCtrl)
            nextPreview = applyGeometryCommandDirect(nextPreview, t, localPts, ctrl = effectiveCtrl)
        }
        preview = nextPreview
        pendingObjects = cmds
        pending = cmds.singleOrNull()
        cagePendingLayerArgs = if (objectMode && !editing && !outcome.cage.warped) {
            PendingLayerMoveArgs(targets, worlds, movedSets)
        } else null
    } catch (failure: Exception) {
        error = failure.message
    }
}

internal fun CanvasEditor.clearCageDragState() {
    cageDragging = false
    cageAnchorDragging = false
    activeCageHandle = CageHandle.None
    cageAtPress = null
    cageTargetsAtPress = emptyList()
    cagePressWorlds = emptyMap()
    cagePendingLayerArgs = null
    cageReadout = null
    softWeightsAtPress = emptyList()
    axis = null
}

internal fun CanvasEditor.releaseCageDrag() {
    val restore = cageAtPress
    val cmds = pendingObjects.ifEmpty { listOfNotNull(pending) }
    val deferredLayerArgs = cagePendingLayerArgs
    val didMove = moved
    clearCageDragState()
    dragging = false
    ctrlAtPress = false
    pending = null
    pendingObjects = emptyList()
    objectTargets = emptyList()
    targetAtPress = null
    original = null
    if (!didMove || cmds.isEmpty()) {
        transformCage = restore
        preview = null
        gestureState = null
        return
    }
    val layers = deferredLayerArgs?.let { wholeLayerTransform(it.targets, it.worlds, it.movedSets) }
    cageCommitInFlight = true
    val onCommitSuccess: () -> Unit = {
        cageCommitInFlight = false
        transformCage = transformCage?.copy(workspaceState = viewModel.currentWorkspaceState())
    }
    val onCommitFailure: () -> Unit = {
        cageCommitInFlight = false
        transformCage = restore
    }
    val committed = if (layers != null) {
        commitLayerTransform(layers, onSuccess = onCommitSuccess, onFailure = onCommitFailure)
    } else {
        commitBatch(commands = cmds, onSuccess = onCommitSuccess, onFailure = onCommitFailure)
    }
    if (!committed) {
        cageCommitInFlight = false
        transformCage = restore
        preview = null
        gestureState = null
    }
}

internal fun CanvasEditor.beginTemporaryWarpImpl(carried: Map<String, Collection<Int>>?) {
    if (!canBeginTemporaryWarp()) return
    showTransformControls = true
    if (transformCageDivisions < 2) transformCageDivisions = 2
    if (carried != null) {
        val source = editSource ?: return
        val targets = transformTargets(source)
        val carriedMap = targets.associate { t ->
            val picked = carried[t.id].orEmpty().filterTo(LinkedHashSet()) { it in 0 until t.count }
            t.id to picked.ifEmpty { (0 until t.count).toSet() }
        }
        transformCage = fitTransformCage(source, targets, carriedMap, transformCageDivisions)
    } else {
        transformCage = null
        activeTransformCage()
    }
}

/** Whether a drag of picked points carries the points around them: Deform's point tools with [softSelection] on. */
internal fun CanvasEditor.softSelectionActive() : Boolean = softSelection && hierarchyMode == EditHierarchyMode.DEFORM &&
    (tool in SELECTION_TOOLS || tool == CanvasTool.TRANSFORM) &&
    // A warp's lattice points are what it picks only with the vertex level on; its Bezier handles take no soft drag.
    target()?.let { it.kind != "warp" || 1 in editLevels } != false

/**
 * How far each point would follow the picked ones, by target id, for the overlay's reach rings: the weights the drag
 * in hand uses, else those a drag would. Kept while nothing it reads changes, as the overlay asks on every frame.
 */
internal fun CanvasEditor.softSelectionReachImpl(viewport: CanvasViewport) : Map<String, FloatArray> {
    if (!softSelectionActive()) return emptyMap()
    if ((boxDrag || cageDragging) && softWeightsAtPress.isNotEmpty()) return objectTargets.zip(softWeightsAtPress).mapNotNull { (t, w) -> w?.let { t.id to it } }.toMap()
    val t = target()?.takeIf { it.kind != "rotation" } ?: return emptyMap()
    val picked = vertices
    if (picked.isEmpty()) return emptyMap()
    val key = listOf(editSource, pose, viewport, softRadius, brushFalloff, picked, t.id, editLevels)
    if (key != softReachKey) {
        softReach = mapOf(t.id to softSelectionWeights(screen(t.geometry.points, t, viewport), picked, (softRadius * viewport.scale).toFloat(), brushFalloff))
        softReachKey = key
    }
    return softReach
}

internal fun CanvasEditor.preciseTransformImpl(vp: CanvasViewport?, first: Float, second: Float, scaleMode: Boolean, rotateMode: Boolean) {
    if (!editable) return
    val viewport = vp ?: this.viewport ?: return
    val targets = transformTargets(model)
    val indexSets = targets.map { gestureIndices(it) }
    val chosen = targets.flatMapIndexed { k, item -> screen(item.geometry.points, item, viewport).filterIndexed { i, _ -> i in indexSets[k] } }
    if (chosen.isEmpty()) return
    // The same anchor the transform box uses, so the panel and a canvas drag turn and scale about one point.
    // A rotation deformer is the exception: it turns about its origin, which is its first axis point.
    val center = when {
        targets.size == 1 && targets[0].kind == "rotation" -> screen(targets[0].geometry.points, targets[0], viewport)[0]
        else -> currentAnchor()?.let { uv -> selectionFrame(viewport)?.withAnchor(uv)?.anchor } ?: selectionPivot(chosen)
    }
    val worlds = targets.map { it.mapping.localToWorld(it.geometry.points) }
    val movedSets = targets.mapIndexed { itemIndex, item ->
        val indices = indexSets[itemIndex]
        val world = worlds[itemIndex]
        screen(item.geometry.points, item, viewport).forEachIndexed { i, p ->
            if (i in indices) {
                val d = p - center
                val destination = when {
                    rotateMode -> { val a = first * PI.toFloat() / 180f; center + Offset(d.x * cos(a) - d.y * sin(a), d.x * sin(a) + d.y * cos(a)) }
                    scaleMode -> center + d * (first / 100f).coerceAtLeast(0.001f)
                    else -> p + Offset(first, second) * viewport.scale.toFloat()
                }
                world[i * 2] = ((destination.x - viewport.offsetX) / viewport.scale).toFloat()
                world[i * 2 + 1] = -((destination.y - viewport.offsetY) / viewport.scale).toFloat()
            }
        }
        indices.toHashSet()
    }
    if (editsMeshGeometry()) keepWeldsTogether(targets, worlds, movedSets)
    val commands = targets.mapIndexed { itemIndex, item ->
        geometryCommand(item, item.mapping.worldToLocal(worlds[itemIndex], item.geometry.points, movedSets[itemIndex]))
    }
    gestureState = null; commitBatch(commands)
}

/**
 * Drops the box a transform drag built.
 *
 * The drag state outlives [release] on purpose. Committing is asynchronous, so clearing it on mouse-up
 * made the box snap to the axis-aligned hull of the already-rotated geometry while the edit was still
 * in flight — the box moved before the artwork it frames had anything to do with the commit. It now
 * holds the gesture's own result and gives way only once the edit lands, or once it is clear none will.
 */
internal fun CanvasEditor.endTransformBox() {
    currentDragBounds = null
}

internal fun CanvasEditor.resolveTransformTargets(source: PuppetModel, expandSelection: Boolean) : List<CanvasTarget> {
    if (objectMode) {
        if (state.selectedDeformerId != null) return listOfNotNull(target(source))
        val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
        return layers.mapNotNull { target(source, it, null) }.distinctBy { it.id }.ifEmpty { listOfNotNull(target(source)) }
    }
    if (editsMeshGeometry()) {
        val activeSelection = weldGroups().expand(selection).filterValues { it.isNotEmpty() }
        if (expandSelection) selection = activeSelection
        return strokeTargets(source).filter { activeSelection[it.id].orEmpty().isNotEmpty() }
    }
    if (editsMeshes()) {
        return editMeshTargets(source).filter { selection[it.id].orEmpty().isNotEmpty() }
    }
    return listOfNotNull(target(source))
}

/** Read-only transform target resolution safe to call during composition and overlay drawing. */
internal fun CanvasEditor.peekTransformTargets(source: PuppetModel) : List<CanvasTarget> =
    resolveTransformTargets(source, expandSelection = false)

/**
 * What a transform gesture edits: in Edit, every mesh with selected points - glue partners included,
 * so a glued point moves on both sides - and otherwise the one mesh or deformer the point tools are
 * working on. Object mode transforms every point of the selected layers or deformer.
 */
internal fun CanvasEditor.transformTargets(source: PuppetModel) : List<CanvasTarget> =
    resolveTransformTargets(source, expandSelection = true)

/**
 * Freezes the pose a transform gesture is about to edit. The handle grab and the body move both
 * start here and differ only in the handle they latch.
 */
internal fun CanvasEditor.beginTransformDrag(source: PuppetModel, targets: List<CanvasTarget>, handle: BoundingHandle, frame: TransformFrame?, viewport: CanvasViewport) {
    val bounds = frame?.bounds
    val pivot = frame?.pivot ?: Offset.Zero
    activeHandle = handle
    original = source
    objectTargets = targets
    targetAtPress = targets.firstOrNull()
    initialBounds = bounds
    // Every point of every target, indexed by vertex index; [dragIndices] picks the ones that move.
    initialScreenPoints = targets.map { screen(it.geometry.points, it, viewport) }
    dragIndices = targets.map { gestureIndices(it) }
    softWeightsAtPress = if (softSelectionActive()) targets.indices.map { i ->
        softSelectionWeights(initialScreenPoints[i], dragIndices[i], (softRadius * viewport.scale).toFloat(), brushFalloff)
    } else emptyList()
    currentDragBounds = bounds
    frameAngleAtPress = frame?.angleDeg ?: frameAngle
    framePivotAtPress = pivot
    anchorUvAtPress = frame?.anchorUv ?: Offset(0.5f, 0.5f)
    frameAnchorAtPress = frame?.anchor ?: pivot
    boxDrag = true
    dragging = true
}
