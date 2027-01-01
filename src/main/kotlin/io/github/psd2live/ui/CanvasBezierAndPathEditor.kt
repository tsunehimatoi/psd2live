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

/** Anchors whose tangent handles should be rendered and prioritized for hit-testing right now. */
internal fun CanvasEditor.revealedBezierAnchorsImpl() : Set<Pair<Int, Int>> = buildSet {
    selectedBezierAnchor?.let(::add)
    activeBezierAnchor?.let(::add)
    activeBezierHandle?.let { add(it.first to it.second) }
    hoveredBezierAnchor?.let(::add)
    hoveredBezierHandle?.let { add(it.first to it.second) }
    stickyBezierHoverAnchor?.let(::add)
}

/** Nearest path control point under the pointer, within [radius] screen px. */
internal fun CanvasEditor.pathControlHit(
    pos: Offset,
    t: CanvasTarget,
    viewport: CanvasViewport,
    radius: Float = 10f,
    onlyActive: Boolean = false,
) : Pair<DeformPath, Int>? {
    val candidates = if (onlyActive) paths().filter { it.id == activePath } else paths()
    return candidates.flatMap { path ->
        screen(
            DeformPathTools.positions(path, t.geometry.points).flatMap { listOf(it.first, it.second) }.toFloatArray(),
            t,
            viewport,
        ).mapIndexed { i, p -> Triple(path, i, (p - pos).getDistance()) }
    }.filter { it.third <= radius }.minByOrNull { it.third }?.let { it.first to it.second }
}

/** Nearest path whose sampled curve is under the pointer. */
internal fun CanvasEditor.pathCurveHit(
    pos: Offset,
    t: CanvasTarget,
    viewport: CanvasViewport,
    radius: Float = 9f,
) : DeformPath? = paths().mapNotNull { path ->
    val points = DeformPathTools.positions(path, t.geometry.points)
    val curve = DeformPathTools.curve(points, path.points.map { it.corner }, path.closed)
    val scr = screen(curve.flatMap { listOf(it.first, it.second) }.toFloatArray(), t, viewport)
    val dist = scr.zipWithNext().minOfOrNull { (a, b) -> distanceToSegment(pos, a, b) } ?: Float.MAX_VALUE
    if (dist < radius) path to dist else null
}.minByOrNull { it.second }?.first

/**
 * Starts a path-point drag, or selects / Ctrl-inserts on the curve.
 * Returns true when the pointer was over a path so the caller should not fall through to object/mesh picks.
 */
internal fun CanvasEditor.beginPathInteraction(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, ctrl: Boolean) : Boolean {
    val hit = pathControlHit(pos, t, viewport)
    if (hit != null) {
        activePath = hit.first.id
        pathPoint = hit.second
        clearMeshElementSelection()
        targetAtPress = t
        original = model
        pathDragging = true
        dragging = true
        return true
    }
    val curveHit = pathCurveHit(pos, t, viewport) ?: return false
    activePath = curveHit.id
    pathPoint = -1
    pathDragging = false
    clearMeshElementSelection()
    if (ctrl) {
        val points = DeformPathTools.positions(curveHit, t.geometry.points)
        val screens = screen(points.flatMap { listOf(it.first, it.second) }.toFloatArray(), t, viewport)
        val segment = (0 until if (curveHit.closed) points.size else points.size - 1)
            .minByOrNull { i -> distanceToSegment(pos, screens[i], screens[(i + 1) % points.size]) } ?: 0
        val point = local(pos, t, viewport, points[segment])
        val bound = DeformPathTools.bind(t.geometry.points, t.indices, point.first, point.second)
        changePath { it.copy(points = it.points.take(segment + 1) + bound + it.points.drop(segment + 1)) }
        pathPoint = segment + 1
    }
    return true
}

/** Ends a path-handle gesture without dropping the selected path / point highlight. */
internal fun CanvasEditor.endPathDrag() {
    pathDragging = false
}

/** Clears path point selection so mesh edits cannot drag a lingering path handle. */
internal fun CanvasEditor.clearPathPointSelection() {
    pathDragging = false
    pathPoint = -1
}

/**
 * Binding edit lives in EDIT; deformation lives in DEFORM.
 * SELECT never edits path handles — object mode only picks whole parts.
 */
internal fun CanvasEditor.pathPointsInteractive() : Boolean {
    val t = target() ?: return false
    return t.kind == "mesh" && paths().isNotEmpty() && (
        tool == CanvasTool.CREATE_DEFORM_PATH ||
            hierarchyMode == EditHierarchyMode.DEFORM ||
            hierarchyMode == EditHierarchyMode.EDIT
        )
}

/**
 * Whether the deform levels apply to the target in hand: only a warp has a lattice of its own for each, its grid
 * points at level 1 and its Bezier handles over them at level 2, either alone or both together; everything else
 * deforms alike at any.
 */
internal fun CanvasEditor.deformLevelsShownImpl() : Boolean = hierarchyMode == EditHierarchyMode.DEFORM && target()?.kind == "warp"

internal fun CanvasEditor.switchEditLevels(levels: Set<Int>) {
    if (levels.isEmpty()) return
    editLevels = levels
    // The lattice's points take no edits without the vertex level, so a selection of them would only be moved by
    // the transform box unseen.
    if (1 !in levels && target()?.kind == "warp") selection = emptyMap()
    if (2 in levels && hierarchyMode == EditHierarchyMode.DEFORM) {
        ensureBezierState()
    }
    clearHover()
}

internal fun CanvasEditor.bezierRequest(t: CanvasTarget) = buildJsonObject {
    put("target", "warp:${t.id}")
    put("coordinate", buildJsonObject { coordinate(t).forEach { (id, value) -> put(id, value) } })
    put("pose", buildJsonObject { pose.forEach { (id, value) -> put(id, value) } })
}

internal fun CanvasEditor.setBezierDivisionsLiveImpl(token: String, rows: Int, columns: Int) {
    val t = target()?.takeIf { it.kind == "warp" } ?: return
    viewModel.applyWarpControlField(token, "warp_bezier_divisions", JsonObject(bezierRequest(t) + buildJsonObject {
        put("rows", rows); put("columns", columns)
    }))
}

internal fun CanvasEditor.ensureBezierStateImpl() {
    val t = target()
    if (t != null && t.kind == "warp") {
        val warp = model.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id }
        if (warp != null) {
            val rows = warp.rows
            val cols = warp.columns
            val (bRows, bCols) = warpBezierDivisions[t.id] ?: (2 to 2)
            val cur = bezierState
            if (cur == null || bezierTargetId != t.id || cur.bezierRows != bRows || cur.bezierCols != bCols ||
                (!dragging && !busy && bezierSourcePoints?.contentEquals(t.geometry.points) != true)) {
                val targetChanged = bezierTargetId != t.id
                val controls = SceneBezierEdits.read(model, t.id, coordinate(t), pose)
                bezierState = controls.state
                bezierResidual = controls.residual
                bezierTargetId = t.id
                bezierSourcePoints = t.geometry.points.copyOf()
                if (targetChanged || selectedBezierAnchor !in controls.state.anchors) {
                    selectedBezierAnchor = null
                }
                if (targetChanged || stickyBezierHoverAnchorBacking !in controls.state.anchors) {
                    stickyBezierHoverAnchorBacking = null
                }
            }
        }
    } else {
        bezierState = null
        selectedBezierAnchor = null
        stickyBezierHoverAnchorBacking = null
    }
}

/** Refit Level-2 Bezier anchors and handles from the current warp lattice and persist the sampled result. */
internal fun CanvasEditor.resetBezierControlPointsImpl() {
	val t = target() ?: return
	if (t.kind != "warp" || !editable || busy) return
	val warp = model.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id } ?: return
	clearHover()
	commit(SceneBezierEdits.prepare(model, "reset", bezierRequest(t)))
}

internal fun CanvasEditor.applyBezierPreview(source: PuppetModel, t: CanvasTarget, effectiveCtrl: Boolean) : Boolean {
    val state = bezierState ?: return false
    val warp = source.deformers.filterIsInstance<Deformer.Warp>().firstOrNull { it.id.raw == t.id } ?: return false
    val evaluated = state.evaluateLattice(warp.rows, warp.columns).also { points ->
        require(points.size == bezierResidual.size)
        for (index in points.indices) points[index] += bezierResidual[index]
    }
    // Keep the authored handles when this lattice is committed. Reconstructing them
    // from sampled anchors would straighten the curves before the next gesture.
    bezierSourcePoints = evaluated.copyOf()
    val cmd = SceneBezierEdits.materialize(
        source,
        t.id,
        coordinate(t),
        pose,
        SceneBezierEdits.Controls(state, bezierResidual),
        preserveChildren = effectiveCtrl,
    )
    preview = SceneCommandApplier.apply(source, cmd)
    pending = cmd
    return true
}

/**
 * Fresh hit-test for Level-2 Warp Bezier handles and anchors at [pos].
 *
 * Only tangent handles belonging to currently revealed anchors (selected, active, or within the hover
 * corridor) are hit-tested so clicks always match visible handles and never grab invisible ones.
 */
internal fun CanvasEditor.hitTestBezier(
    pos: Offset,
    t: CanvasTarget,
    viewport: CanvasViewport,
    extraRevealedAnchor: Pair<Int, Int>? = null,
) : Pair<Triple<Int, Int, BezierHandleDir>?, Pair<Int, Int>?> {
    ensureBezierState()
    val bState = bezierState ?: return null to null
    val revealed = buildSet {
        selectedBezierAnchor?.let(::add)
        activeBezierAnchor?.let(::add)
        activeBezierHandle?.let { add(it.first to it.second) }
        hoveredBezierAnchorBacking?.let(::add)
        hoveredBezierHandleBacking?.let { add(it.first to it.second) }
        stickyBezierHoverAnchorBacking?.let(::add)
        extraRevealedAnchor?.let(::add)
    }
    var bestHandleDist = Float.MAX_VALUE
    var bestHandle: Triple<Int, Int, BezierHandleDir>? = null
    if (revealed.isNotEmpty()) {
        bState.handles.forEach { (key, handle) ->
            if ((key.first to key.second) !in revealed) return@forEach
            val sp = screen(floatArrayOf(handle.x, handle.y), t, viewport).firstOrNull() ?: return@forEach
            val dist = (sp - pos).getDistance()
            if (dist <= 11f && dist < bestHandleDist) {
                bestHandleDist = dist
                bestHandle = key
            }
        }
        if (bestHandle != null) return bestHandle to null
    }

    var bestAnchorDist = Float.MAX_VALUE
    var bestAnchor: Pair<Int, Int>? = null
    bState.anchors.forEach { (key, anchor) ->
        val sp = screen(floatArrayOf(anchor.x, anchor.y), t, viewport).firstOrNull() ?: return@forEach
        val dist = (sp - pos).getDistance()
        if (dist <= 11f && dist < bestAnchorDist) {
            bestAnchorDist = dist
            bestAnchor = key
        }
    }
    return null to bestAnchor
}

/**
 * Keeps hover-revealed tangent handles alive while the pointer moves off [anchor] along one of its
 * handle stems toward the handle diamond, so hovering an anchor and sliding to its handle never drops it.
 */
internal fun CanvasEditor.isInBezierHandleCorridor(
    pos: Offset,
    anchor: Pair<Int, Int>,
    t: CanvasTarget,
    viewport: CanvasViewport,
) : Boolean {
    val bState = bezierState ?: return false
    val anchorPt = bState.anchors[anchor] ?: return false
    val ap = screen(floatArrayOf(anchorPt.x, anchorPt.y), t, viewport).firstOrNull() ?: return false
    if ((pos - ap).getDistance() <= 24f) return true
    for ((key, handle) in bState.handles) {
        if (key.first != anchor.first || key.second != anchor.second) continue
        val hp = screen(floatArrayOf(handle.x, handle.y), t, viewport).firstOrNull() ?: continue
        if (distanceToSegment(pos, ap, hp) <= 24f) return true
    }
    return false
}

internal fun CanvasEditor.finishPathImpl() {
    val t = target() ?: return
    if (draft.size < 2 || t.kind != "mesh") return
    val input = pathInput ?: return
    val frame = input.frame
    try {
        val previous = input.model.rig.puppet.deformPaths.firstOrNull { it.id == draftPathId }
        val points = input.inputs.mapIndexed { i, p -> DeformPathTools.bind(frame.geometry.points, frame.indices, p.first, p.second, previous?.points?.getOrNull(i)?.corner ?: false) }
        val path = previous?.copy(points = points, closed = if (previous.closed) previous.closed else pathClosed)
            ?: DeformPath(
                StableIds.fresh(StableIds.stem("path_", frame.id, input.inputs)) { id -> input.model.rig.puppet.deformPaths.any { it.id == id } },
                DrawableId(frame.id),
                points,
                pathWidth,
                hardness = pathHardness,
                closed = pathClosed && points.size >= 3,
                editLevel = pathLevel,
            )
        commitInput(input, listOf(SceneCommandApplier.encodeDeformPath(path))) {
            if (pathInput === input) pathInput = null
            activePath = path.id; drawingPath = false; draft = emptyList()
            placement = null
            // After binding, enter EDIT so dragging control points rebinds without deforming.
            createSessionReturnMode = null
            hierarchyMode = EditHierarchyMode.EDIT
            tool = CanvasTool.SELECT
            pathClosed = false
            clearHover()
        }
    } catch (e: Exception) { error = e.message }
}

internal fun CanvasEditor.changePathImpl(update: (DeformPath) -> DeformPath) {
    try { selectedPath()?.let { gestureState = null; commit(SceneCommandApplier.encodeDeformPath(update(it))) } }
    catch (failure: IllegalArgumentException) { error = failure.message }
}

internal fun CanvasEditor.extendPathImpl() {
    val t = target() ?: return; val path = selectedPath() ?: return
    if (path.closed) return
    draft = DeformPathTools.positions(path, t.geometry.points); draftPathId = path.id; drawingPath = true; tool = CanvasTool.CREATE_DEFORM_PATH
    pathInput = startInput(t.id, t, draft)
}

internal fun CanvasEditor.deletePathPointImpl() {
    val p = selectedPath() ?: return
    if (pathPoint >= 0 && p.points.size > 2) changePath { it.copy(points = it.points.filterIndexed { i, _ -> i != pathPoint }) }
    else { gestureState = null; commit(buildJsonObject { put("op", "path_delete"); put("id", p.id) }); activePath = null }
    pathPoint = -1
}
