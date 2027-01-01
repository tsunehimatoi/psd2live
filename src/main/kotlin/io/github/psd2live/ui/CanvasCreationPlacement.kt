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
 * Arms a creation tool. With a valid selection, enters place-then-confirm; otherwise waits for a pick.
 */
internal fun CanvasEditor.activateCreationTool(next: CanvasTool) {
    // Creation works on drawables and deformers; the skeleton target gives way, keeping its edit.
    if (skeletonSelected) deselectSkeleton()
    if (hierarchyMode == EditHierarchyMode.PAINT) {
        leavePaintForCreation()
    }
    if (next == CanvasTool.GLUE) {
        if (createSessionReturnMode == null) createSessionReturnMode = hierarchyMode
        cancel()
        deferredMode = null
        tool = next
        error = null
        clearHover()
        return
    }
    if (next == CanvasTool.CREATE_DEFORM_PATH) {
        if (target()?.kind != "mesh") {
            deferCreation(next)
            return
        }
        beginPlacement(
            kind = CreatePlacementKind.PATH,
            relation = CreateRelation.AS_CHILD,
            anchorKind = "mesh",
            anchorId = target()!!.id,
            anchorLabel = model.drawables.firstOrNull { it.id.raw == target()!!.id }?.name ?: target()!!.id,
            meshIds = listOf(target()!!.id),
        )
        return
    }
    val meshTarget = target()?.takeIf { it.kind == "mesh" }
    val deformerId = state.selectedDeformerId
    when {
        next == CanvasTool.CREATE_WARP && warpAddTo == WarpAddTo.CHILD_OF_SELECTED_DEFORMER && deformerId != null -> {
            val d = model.deformers.firstOrNull { it.id.raw == deformerId } ?: run { deferCreation(next); return }
            beginPlacement(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, "deformer", d.id.raw, d.name, emptyList())
        }
        meshTarget != null -> {
            val kind = if (next == CanvasTool.CREATE_ROTATION) CreatePlacementKind.ROTATION else CreatePlacementKind.WARP
            val name = model.drawables.firstOrNull { it.id.raw == meshTarget.id }?.name ?: meshTarget.id
            val meshes = objects.mapNotNull { target(model, it, null)?.takeIf { t -> t.kind == "mesh" }?.id }
                .ifEmpty { listOf(meshTarget.id) }
            beginPlacement(kind, CreateRelation.AS_PARENT, "mesh", meshTarget.id, name, meshes)
        }
        deformerId != null && next == CanvasTool.CREATE_WARP -> {
            val d = model.deformers.firstOrNull { it.id.raw == deformerId } ?: run { deferCreation(next); return }
            beginPlacement(CreatePlacementKind.WARP, CreateRelation.AS_CHILD, "deformer", d.id.raw, d.name, emptyList())
        }
        else -> deferCreation(next)
    }
}

/**
 * Starts place-then-confirm from the hierarchy tree (Blender-style Add Parent / Add Child).
 * [anchorId] is a drawable id when [anchorIsDeformer] is false, else a deformer id.
 */
internal fun CanvasEditor.beginTreeCreateImpl(kind: CreatePlacementKind, relation: CreateRelation, anchorIsDeformer: Boolean, anchorId: String) {
    if (busy || !editable) return
    if (hierarchyMode == EditHierarchyMode.PAINT) leavePaintForCreation()
    if (anchorIsDeformer) {
        val d = model.deformers.firstOrNull { it.id.raw == anchorId } ?: return
        selectDeformer(anchorId)
        when (kind) {
            CreatePlacementKind.PATH -> return // paths attach via other entry points
            CreatePlacementKind.WARP -> {
                val meshes = if (relation == CreateRelation.AS_PARENT) {
                    descendantMeshIds(anchorId)
                } else {
                    model.drawables.filter { it.parentDeformerId?.raw == anchorId }.map { it.id.raw }
                }
                beginPlacement(kind, relation, "deformer", anchorId, d.name, meshes)
            }
            CreatePlacementKind.ROTATION -> {
                // Remount the deformer itself; descendant meshes are listed for scope preview only.
                val meshes = descendantMeshIds(anchorId)
                beginPlacement(kind, CreateRelation.AS_PARENT, "deformer", anchorId, d.name, meshes)
            }
        }
    } else {
        val drawable = model.drawables.firstOrNull { it.id.raw == anchorId } ?: return
        val layer = state.previewModel?.rig?.layerIdByDrawableId?.get(drawable.id.raw)
        if (layer != null) selectLayer(layer)
        when (kind) {
            CreatePlacementKind.PATH -> beginPlacement(
                CreatePlacementKind.PATH, CreateRelation.AS_CHILD, "mesh", drawable.id.raw, drawable.name, listOf(drawable.id.raw),
            )
            CreatePlacementKind.WARP, CreatePlacementKind.ROTATION -> {
                beginPlacement(kind, CreateRelation.AS_PARENT, "mesh", drawable.id.raw, drawable.name, listOf(drawable.id.raw))
            }
        }
    }
}

/**
 * Selects an imported image for the transform tool in object mode: the import is committed with its mesh, and moving,
 * scaling or rotating it is the same mesh edit as for any object.
 */
internal fun CanvasEditor.selectImportedLayerImpl(layerId: String) {
    cancel()
    deferredMode = null
    hierarchyMode = EditHierarchyMode.DEFORM
    tool = CanvasTool.SELECT
    selectLayer(layerId)
    error = null
    clearHover()
}

internal fun CanvasEditor.descendantMeshIds(deformerId: String) : List<String> {
    val byParent = model.deformers.groupBy { it.parent?.raw }
    val under = mutableSetOf<String>()
    fun walk(id: String) {
        under.add(id)
        byParent[id].orEmpty().forEach { walk(it.id.raw) }
    }
    walk(deformerId)
    return model.drawables.filter { it.parentDeformerId?.raw in under }.map { it.id.raw }
}

internal fun CanvasEditor.beginPlacement(
    kind: CreatePlacementKind,
    relation: CreateRelation,
    anchorKind: String,
    anchorId: String,
    anchorLabel: String,
    meshIds: List<String>,
) {
    if (createSessionReturnMode == null) createSessionReturnMode = hierarchyMode
    cancelKeepingReturnMode()
    deferredMode = null
    placementInput = null; pathInput = null
    val spaceParentId = resolvePlacementSpaceParent(relation, anchorKind, anchorId, meshIds)
    val local = placementLocalBounds(meshIds, anchorKind, anchorId, spaceParentId)
    val cx = local[0] + local[2] / 2f
    val cy = local[1] + local[3] / 2f
    val parentIsWarp = spaceParentId != null &&
        model.deformers.any { it.id.raw == spaceParentId && it is Deformer.Warp }
    // Handle lengths are model units even when the pivot is in a warp's UV space.
    val tipLen = if (parentIsWarp) 100f else max(local[2], local[3]) * 0.35f + 40f
    val name = when (kind) {
        CreatePlacementKind.WARP -> tr("editor.defaultWarpName", anchorLabel)
        CreatePlacementKind.ROTATION -> tr("editor.defaultRotationName", anchorLabel)
        CreatePlacementKind.PATH -> anchorLabel
    }
    val part = warpCreatePartId
        ?: meshIds.firstOrNull()?.let { model.partByDrawable()[DrawableId(it)]?.raw }
        ?: (anchorKind == "deformer").takeIf { it }?.let {
            model.deformers.firstOrNull { d -> d.id.raw == anchorId }?.partId?.raw
        }
    placement = CreatePlacement(
        kind = kind,
        relation = relation,
        anchorKind = anchorKind,
        anchorId = anchorId,
        anchorLabel = anchorLabel,
        meshIds = meshIds,
        spaceParentId = spaceParentId,
        name = name,
        partId = part,
        localX = local[0],
        localY = local[1],
        localW = local[2].coerceAtLeast(1e-3f),
        localH = local[3].coerceAtLeast(1e-3f),
        originX = cx,
        originY = cy,
        tipX = cx + tipLen,
        tipY = cy,
        rows = warpCreateGridRows,
        cols = warpCreateGridCols,
        bezierRows = warpCreateBezierRows,
        bezierCols = warpCreateBezierCols,
    )
    if (kind == CreatePlacementKind.WARP || kind == CreatePlacementKind.ROTATION) {
        placementInput = startInput(anchorId, placementMapping(spaceParentId), emptyList<Unit>())
    }
    tool = when (kind) {
        CreatePlacementKind.WARP -> CanvasTool.CREATE_WARP
        CreatePlacementKind.ROTATION -> CanvasTool.CREATE_ROTATION
        CreatePlacementKind.PATH -> CanvasTool.CREATE_DEFORM_PATH
    }
    if (kind == CreatePlacementKind.PATH) {
        drawingPath = true
        draft = emptyList()
        draftPathId = null
        pathClosed = false
    }
    error = null
    clearHover()
}

/** Parent id the new deformer will live under — same rules as [commitPlacedWarp] / [CanvasEdits]. */
internal fun CanvasEditor.resolvePlacementSpaceParent(
    relation: CreateRelation,
    anchorKind: String,
    anchorId: String,
    meshIds: List<String>,
) : String? = when {
    relation == CreateRelation.AS_CHILD && anchorKind == "deformer" -> anchorId
    relation == CreateRelation.AS_PARENT && anchorKind == "deformer" ->
        model.deformers.firstOrNull { it.id.raw == anchorId }?.parent?.raw
    else -> meshIds.firstOrNull()?.let { mid ->
        model.drawables.firstOrNull { it.id.raw == mid }?.parentDeformerId?.raw
    }
}

/**
 * Parent-local AABB [x,y,w,h] for the placement ghost.
 * Uses mesh / deformer geometry points directly — same source as create-from-selection —
 * never camera-world envelopes.
 */
internal fun CanvasEditor.placementLocalBounds(
    meshIds: List<String>,
    anchorKind: String,
    anchorId: String,
    spaceParentId: String?,
) : FloatArray {
    val pts = mutableListOf<Float>()
    for (id in meshIds) {
        val layer = state.previewModel?.rig?.layerIdByDrawableId?.get(id) ?: continue
        val t = target(model, layer, null) ?: continue
        pts.addAll(t.geometry.points.toList())
    }
    if (pts.isEmpty() && anchorKind == "deformer") {
        if (spaceParentId == anchorId) {
            // Empty child under [anchorId]: cover the parent's local domain.
            val parent = model.deformers.firstOrNull { it.id.raw == anchorId }
            return when (parent) {
                is Deformer.Warp -> floatArrayOf(-0.05f, -0.05f, 1.1f, 1.1f)
                is Deformer.Rotation -> floatArrayOf(-55f, -55f, 110f, 110f)
                null -> floatArrayOf(-50f, -50f, 100f, 100f)
            }
        }
        val t = target(model, null, anchorId)
        if (t != null) pts.addAll(t.geometry.points.toList())
    }
    if (pts.size < 4) {
        val underWarp = spaceParentId != null &&
            model.deformers.any { it.id.raw == spaceParentId && it is Deformer.Warp }
        return if (underWarp) floatArrayOf(-0.05f, -0.05f, 1.1f, 1.1f)
        else floatArrayOf(-50f, -50f, 100f, 100f)
    }
    val b = RigGeometryTools.bounds(pts.toFloatArray())
    return floatArrayOf(
        b[0] - b[2] * 0.05f,
        b[1] - b[3] * 0.05f,
        b[2] * 1.1f,
        b[3] * 1.1f,
    )
}

internal fun CanvasEditor.cancelKeepingReturnMode() {
    val keep = createSessionReturnMode
    cancel()
    createSessionReturnMode = keep
}

internal fun CanvasEditor.updatePlacementGridImpl(rows: Int, cols: Int) {
    placement = placement?.copy(rows = rows.coerceIn(1, 32), cols = cols.coerceIn(1, 32))
    warpCreateGridRows = rows.coerceIn(1, 32)
    warpCreateGridCols = cols.coerceIn(1, 32)
}

internal fun CanvasEditor.updatePlacementBezierImpl(rows: Int, cols: Int) {
    placement = placement?.copy(bezierRows = rows.coerceIn(1, 16), bezierCols = cols.coerceIn(1, 16))
    warpCreateBezierRows = rows.coerceIn(1, 16)
    warpCreateBezierCols = cols.coerceIn(1, 16)
}

internal fun CanvasEditor.updatePlacementRotationDirectionImpl(deg: Float) {
    val p = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION } ?: return
    val parentIsWarp = p.spaceParentId != null &&
        model.deformers.any { it.id.raw == p.spaceParentId && it is Deformer.Warp }
    val minLen = if (parentIsWarp) 0.05f else 20f
    val len = hypot(p.tipX - p.originX, p.tipY - p.originY).coerceAtLeast(minLen)
    val rad = Math.toRadians(deg.toDouble())
    placement = p.copy(
        tipX = p.originX + (len * cos(rad)).toFloat(),
        tipY = p.originY + (len * sin(rad)).toFloat(),
    )
}

internal fun CanvasEditor.clearPlacementUi() {
    placement = null
    placementInput = null; pathInput = null
    placementHandle = PlacementHandle.NONE
    placementDragStart = null
    placementDragSnapshot = null
    drawingPath = false
    draft = emptyList()
    val returnMode = createSessionReturnMode
    createSessionReturnMode = null
    if (returnMode != null && returnMode != hierarchyMode && returnMode != EditHierarchyMode.PAINT) {
        hierarchyMode = returnMode
    }
    tool = CanvasTool.SELECT
    clearHover()
}

/** Commits the placed ghost into the model. */
internal fun CanvasEditor.confirmPlacementImpl() {
    val p = placement ?: return
    if (!editable || busy) return
    when (p.kind) {
        CreatePlacementKind.PATH -> {
            if (draft.size >= 2) finishPath()
            else error = tr("editor.placementPathNeedPoints")
            return
        }
        CreatePlacementKind.WARP -> commitPlacedWarp(p)
        CreatePlacementKind.ROTATION -> commitPlacedRotation(p)
    }
}

/** A new deformer's ID made from what creates it (StableIds): the same gesture on the same rig names the same object. */
internal fun CanvasEditor.newDeformerId(prefix: String, vararg inputs: Any?) : String =
    StableIds.fresh(StableIds.stem(prefix, *inputs)) { id -> model.deformers.any { it.id.raw == id } }

internal fun CanvasEditor.commitPlacedWarp(p: CreatePlacement) {
    val id = newDeformerId("Warp_", p)
    val cmd = buildJsonObject {
        put("op", "canvas_create_warp")
        put("id", id)
        put("name", p.name)
        put("rows", p.rows)
        put("columns", p.cols)
        if (p.partId != null) put("part_id", p.partId!!)
        // Bounds already parent-local, as the command takes them.
        put("bounds", buildJsonObject {
            put("x", p.localX); put("y", p.localY); put("w", p.localW); put("h", p.localH)
        })
        when {
            p.relation == CreateRelation.AS_CHILD && p.anchorKind == "deformer" && p.meshIds.isEmpty() -> {
                put("add_to", "child_of_deformer")
                put("parent_id", p.anchorId)
                put("meshes", JsonArray(emptyList()))
            }
            p.relation == CreateRelation.AS_PARENT && p.anchorKind == "deformer" -> {
                put("add_to", "parent_of_deformer")
                put("deformer_id", p.anchorId)
                put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
            }
            else -> {
                put("add_to", "parent_of_selected")
                put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
            }
        }
    }
    val input = placementInput ?: return
    val controls = try {
        SceneBezierEdits.prepare(CanvasEdits.apply(input.model.rig.puppet, cmd), "divisions", buildJsonObject {
            put("target", "warp:$id"); put("rows", p.bezierRows); put("columns", p.bezierCols)
        })
    } catch (failure: Exception) { error = failure.message; return }
    commitPlacedInput(input, listOf(cmd, controls), id)
}

internal fun CanvasEditor.commitPlacedRotation(p: CreatePlacement) {
    val id = newDeformerId("Rotation_", p)
    val angleDeg = Math.toDegrees(
        atan2((p.tipY - p.originY).toDouble(), (p.tipX - p.originX).toDouble()),
    ).toFloat()
    val cmd = buildJsonObject {
        put("op", "canvas_create_rotation")
        put("preservePose", true)
        put("id", id)
        put("name", p.name)
        if (p.partId != null) put("part_id", p.partId!!)
        // Origin already parent-local — same as create-from-selection.
        put("origin", JsonArray(listOf(p.originX, p.originY).map(::JsonPrimitive)))
        put("angle", angleDeg)
        put("handle_length", hypot(p.tipX - p.originX, p.tipY - p.originY).coerceAtLeast(1e-4f))
        when {
            p.relation == CreateRelation.AS_PARENT && p.anchorKind == "deformer" -> {
                put("add_to", "parent_of_deformer")
                put("deformer_id", p.anchorId)
            }
            else -> {
                require(p.meshIds.isNotEmpty()) { "Rotation needs meshes" }
                put("add_to", "parent_of_selected")
                put("meshes", JsonArray(p.meshIds.map(::JsonPrimitive)))
            }
        }
    }
    commitPlacedInput(placementInput ?: return, listOf(cmd), id)
}

/** The ghost stays up until the write lands, so a refused one can be adjusted or cancelled. */
internal fun CanvasEditor.commitPlacedInput(input: CanvasInputBuffer<Unit, DrawableSpaceMapping>, commands: List<JsonObject>, id: String) {
    commitInput(input, commands) {
        if (placementInput === input) { placementInput = null; placement = null }
        finishCreateSession(id)
    }
}

/** Confirms a multi-input draft against its own start; a refused write leaves the draft open for Esc. */
internal fun <I, F> CanvasEditor.commitInput(input: CanvasInputBuffer<I, F>, commands: List<JsonObject>, onSuccess: () -> Unit) {
    topologyFills = null
    if (!editable || !input.open) return
    when (val submit = input.submit(draftScope(), JsonArray(commands))) {
        is CanvasDraftSubmit.Rejected -> error = submit.failure
        CanvasDraftSubmit.Unchanged -> onSuccess()
        is CanvasDraftSubmit.Write -> {
            preview = submit.preview; busy = true; error = null
            viewModel.saveAuthoringEdits(submit.state, submit.edits) { failure ->
                busy = false; preview = null; error = failure
                if (input.settle(failure)) onSuccess()
            }
        }
    }
}

/** Mapping for [CreatePlacement.spaceParentId]; root uses identity (model with camera Y-flip). */
internal fun CanvasEditor.placementMapping(spaceParentId: String?) : DrawableSpaceMapping {
    placementInput?.takeIf { placement?.spaceParentId == spaceParentId }?.let { return it.frame }
    if (spaceParentId == null) return DrawableSpaceMapping(null)
    val world = targetCache(model).worlds[DeformerId(spaceParentId)]
        ?: error("Parent deformer world unavailable: $spaceParentId")
    return DrawableSpaceMapping(world)
}

internal fun CanvasEditor.placementLocalToScreen(
    lx: Float,
    ly: Float,
    viewport: CanvasViewport,
    mapping: DrawableSpaceMapping,
) : Offset {
    val w = mapping.localToWorld(floatArrayOf(lx, ly))
    return Offset(viewport.x(w[0]).toFloat(), viewport.yFromWorld(w[1]).toFloat())
}

internal fun CanvasEditor.rotationProjection(ox: Float, oy: Float, viewport: CanvasViewport, mapping: DrawableSpaceMapping) =
    RotationGuideProjection(Offset(ox, oy), mapping) { x, y ->
        Offset(viewport.x(x).toFloat(), viewport.yFromWorld(y).toFloat())
    }

internal fun CanvasEditor.placementScreenToLocal(
    point: Offset,
    viewport: CanvasViewport,
    mapping: DrawableSpaceMapping,
    seed: Pair<Float, Float>,
) : Pair<Float, Float> {
    val world = floatArrayOf(
        ((point.x - viewport.offsetX) / viewport.scale).toFloat(),
        -((point.y - viewport.offsetY) / viewport.scale).toFloat(),
    )
    val out = mapping.worldToLocalLinearized(world, floatArrayOf(seed.first, seed.second), world, setOf(0))
    return out[0] to out[1]
}

/** Screen AABB of the four projected parent-local corners (display / hit-test only). */
internal fun CanvasEditor.placementScreenRectImpl(viewport: CanvasViewport) : Rect? {
    val p = placement ?: return null
    return when (p.kind) {
        CreatePlacementKind.WARP -> placementScreenRectOf(p, viewport)
        else -> null
    }
}

internal fun CanvasEditor.placementScreenRectOf(p: CreatePlacement, viewport: CanvasViewport) : Rect? {
    if (p.kind != CreatePlacementKind.WARP) return null
    val mapping = placementMapping(p.spaceParentId)
    val corners = listOf(
        p.localX to p.localY,
        p.localX + p.localW to p.localY,
        p.localX to p.localY + p.localH,
        p.localX + p.localW to p.localY + p.localH,
    ).map { (lx, ly) -> placementLocalToScreen(lx, ly, viewport, mapping) }
    return Rect(
        corners.minOf { it.x },
        corners.minOf { it.y },
        corners.maxOf { it.x },
        corners.maxOf { it.y },
    )
}

internal fun CanvasEditor.placementPivotScreenImpl(viewport: CanvasViewport) : Pair<Offset, Offset>? {
    val p = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION } ?: return null
    val mapping = placementMapping(p.spaceParentId)
    val projection = rotationProjection(p.originX, p.originY, viewport, mapping)
    return projection.toScreen(Offset(p.originX, p.originY)) to
        projection.toScreen(Offset(p.tipX, p.tipY))
}

internal fun CanvasEditor.placementFrameOf(p: CreatePlacement, viewport: CanvasViewport) : TransformFrame? {
    val r = placementScreenRectOf(p, viewport) ?: return null
    return TransformFrame(BoundingBox(r.left, r.top, r.right, r.bottom), r.center, 0f).withAnchor(p.anchor)
}

internal fun CanvasEditor.hitPlacementHandle(pos: Offset, viewport: CanvasViewport) : PlacementHandle {
    val p = placement ?: return PlacementHandle.NONE
    when (p.kind) {
        CreatePlacementKind.WARP -> {
            val frame = placementFrameOf(p, viewport) ?: return PlacementHandle.NONE
            placementBoxHandle = transformHandleAt(pos, frame, PLACEMENT_HANDLES)
            return if (placementBoxHandle == BoundingHandle.NONE) PlacementHandle.NONE else PlacementHandle.BOX
        }
        CreatePlacementKind.ROTATION -> {
            val pivots = placementPivotScreen(viewport) ?: return PlacementHandle.NONE
            val (pivot, tip) = pivots
            if ((pos - tip).getDistance() <= 10f) return PlacementHandle.TIP
            if ((pos - pivot).getDistance() <= 10f) return PlacementHandle.PIVOT
            return PlacementHandle.NONE
        }
        CreatePlacementKind.PATH -> return PlacementHandle.NONE
    }
}

/**
 * Drag edits parent-local state. The ghost box drags as the Transform tool's box does - its corners and edges
 * scale (Shift keeps the aspect, Alt grows from the anchor) and its anchor moves - on the screen rectangle, which
 * a Warp then inverts with corner-matched seeds (same reach-uncapped inverse as [local]); body/tip move via
 * local deltas.
 */
internal fun CanvasEditor.applyPlacementDrag(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean) {
    val start = placementDragStart ?: return
    val snap = placementDragSnapshot ?: return
    val p = placement ?: return
    val mapping = placementMapping(snap.spaceParentId)
    if (placementHandle == PlacementHandle.BOX && placementBoxHandle != BoundingHandle.BODY) {
        val frame = placementFrameOf(snap, viewport) ?: return
        if (placementBoxHandle == BoundingHandle.ANCHOR) {
            placement = p.copy(anchor = frame.anchorDraggedTo(pos))
            return
        }
        val box = TransformDrag(placementBoxHandle, frame.bounds, frame.pivot, 0f, start, frame.anchor)
            .apply(pos, null, shift, alt).bounds
        when (p.kind) {
            CreatePlacementKind.WARP -> {
                val local = screenAabbToLocalBounds(Rect(box.minX, box.minY, box.maxX, box.maxY), viewport, snap, mapping)
                placement = p.copy(localX = local[0], localY = local[1], localW = local[2], localH = local[3])
            }
            else -> {}
        }
        return
    }
    when (p.kind) {
        CreatePlacementKind.WARP -> {
            val seed = (snap.localX + snap.localW / 2f) to (snap.localY + snap.localH / 2f)
            val a = placementScreenToLocal(start, viewport, mapping, seed)
            val b = placementScreenToLocal(pos, viewport, mapping, seed)
            placement = p.copy(
                localX = snap.localX + (b.first - a.first),
                localY = snap.localY + (b.second - a.second),
            )
        }
        CreatePlacementKind.ROTATION -> {
            when (placementHandle) {
                PlacementHandle.PIVOT -> {
                    val seed = snap.originX to snap.originY
                    val a = placementScreenToLocal(start, viewport, mapping, seed)
                    val b = placementScreenToLocal(pos, viewport, mapping, seed)
                    val rdx = b.first - a.first
                    val rdy = b.second - a.second
                    placement = p.copy(
                        originX = snap.originX + rdx, originY = snap.originY + rdy,
                        tipX = snap.tipX + rdx, tipY = snap.tipY + rdy,
                    )
                }
                PlacementHandle.TIP -> {
                    val projection = rotationProjection(snap.originX, snap.originY, viewport, mapping)
                    val tip = if (shift) {
                        val screenOrigin = projection.toScreen(Offset(snap.originX, snap.originY))
                        val screenTip = projection.toScreen(Offset(snap.tipX, snap.tipY))
                        val screenLen = (screenTip - screenOrigin).getDistance().coerceAtLeast(1e-4f)
                        val tipScreen = CanvasGestureGeometry.direction(screenOrigin, pos, screenLen, snap = true)
                        projection.toLocal(tipScreen)
                    } else {
                        projection.toLocal(pos)
                    }
                    placement = p.copy(tipX = tip.x, tipY = tip.y)
                }
                else -> {}
            }
        }
        CreatePlacementKind.PATH -> {}
    }
}

/** Invert a screen AABB into parent-local bounds, seeding each corner from the nearest snap corner. */
internal fun CanvasEditor.screenAabbToLocalBounds(
    rect: Rect,
    viewport: CanvasViewport,
    snap: CreatePlacement,
    mapping: DrawableSpaceMapping,
) : FloatArray {
    val localCorners = listOf(
        snap.localX to snap.localY,
        snap.localX + snap.localW to snap.localY,
        snap.localX to snap.localY + snap.localH,
        snap.localX + snap.localW to snap.localY + snap.localH,
    )
    val projected = localCorners.map { (lx, ly) ->
        placementLocalToScreen(lx, ly, viewport, mapping) to (lx to ly)
    }
    val screenCorners = listOf(
        Offset(rect.left, rect.top),
        Offset(rect.right, rect.top),
        Offset(rect.left, rect.bottom),
        Offset(rect.right, rect.bottom),
    )
    val locals = screenCorners.map { sc ->
        val seed = projected.minBy { (proj, _) -> (proj - sc).getDistance() }.second
        placementScreenToLocal(sc, viewport, mapping, seed)
    }
    val xs = locals.map { it.first }
    val ys = locals.map { it.second }
    val x = xs.min()
    val y = ys.min()
    return floatArrayOf(
        x,
        y,
        (xs.max() - x).coerceAtLeast(1e-6f),
        (ys.max() - y).coerceAtLeast(1e-6f),
    )
}

/** Exit paint into Rig mode so a creation tool can be armed without losing uncommitted strokes. */
internal fun CanvasEditor.leavePaintForCreation() {
    deferredMode = null
    cancel()
    finishPaintSession()
    hierarchyMode = EditHierarchyMode.DEFORM
    selection = emptyMap()
    clearHover()
}

/** Wait in Rig mode for a mesh pick, then re-arm [tool]. */
internal fun CanvasEditor.deferCreation(tool: CanvasTool) {
    val request = DeferredMode(EditHierarchyMode.DEFORM, tool)
    if (!isRigMode) {
        deferredMode = null
        cancel()
        hierarchyMode = EditHierarchyMode.DEFORM
        selection = emptyMap()
        clearHover()
    } else {
        cancel()
    }
    this.tool = CanvasTool.SELECT
    deferredMode = request
}

/**
 * After a successful Warp/Rotation create: select the new deformer and either stay armed
 * (sequential) or restore the mode the create session started from.
 */
internal fun CanvasEditor.finishCreateSession(newDeformerId: String) {
    selection = emptyMap()
    selectDeformer(newDeformerId)
    if (sequentialCreate) {
        // Stay on the create tool; keep return mode for a later exit.
        return
    }
    val returnMode = createSessionReturnMode
    createSessionReturnMode = null
    if (returnMode != null && returnMode != hierarchyMode && returnMode != EditHierarchyMode.PAINT) {
        deferredMode = null
        hierarchyMode = returnMode
        if (returnMode == EditHierarchyMode.DEFORM) {
            if (2 in editLevels) ensureBezierState()
        }
    }
    tool = CanvasTool.SELECT
    clearHover()
}

/** True when the selection's shared parent is already a Warp (grid density is parent-aligned). */
internal fun CanvasEditor.warpCreateParentIsWarpImpl() : Boolean {
    val meshes = selectedCreateMeshIds()
    if (meshes.isEmpty()) return false
    val parents = model.drawables.filter { it.id.raw in meshes }.map { it.parentDeformerId }.distinct()
    if (parents.size != 1) return false
    val parent = parents.first() ?: return false
    return model.deformers.any { it.id == parent && it is Deformer.Warp }
}

/** Deformer and drawable ids affected by the current rotation create (scope preview). */
internal fun CanvasEditor.rotationScopeIdsImpl() : Pair<Set<String>, Set<String>> {
    val place = placement?.takeIf { it.kind == CreatePlacementKind.ROTATION }
    if (place != null) {
        return when {
            place.anchorKind == "deformer" -> {
                val under = mutableSetOf(place.anchorId)
                val byParent = model.deformers.groupBy { it.parent?.raw }
                val stack = ArrayDeque(listOf(place.anchorId))
                while (stack.isNotEmpty()) {
                    val id = stack.removeFirst()
                    byParent[id].orEmpty().forEach { child ->
                        if (under.add(child.id.raw)) stack.add(child.id.raw)
                    }
                }
                under to model.drawables.filter { it.parentDeformerId?.raw in under }.map { it.id.raw }.toSet()
            }
            else -> emptySet<String>() to place.meshIds.toSet()
        }
    }
    val selected = selectedCreateMeshIds()
    if (selected.isEmpty()) return emptySet<String>() to emptySet()
    return emptySet<String>() to selected
}

internal fun CanvasEditor.selectedCreateMeshIds() : Set<String> {
    val fromObjects = objects.mapNotNull { target(model, it, null)?.takeIf { t -> t.kind == "mesh" }?.id }
    if (fromObjects.isNotEmpty()) return fromObjects.toSet()
    return listOfNotNull(target()?.takeIf { it.kind == "mesh" }?.id).toSet()
}

/** Drawable ids of the selected art meshes, in the order they were selected. */
internal fun CanvasEditor.selectedMeshIds() : List<String> {
    val ordered = LinkedHashSet(objects)
    state.selectedLayerId?.let(ordered::add)
    return ordered.mapNotNull { meshDrawableId(it) }.distinct()
}

internal fun CanvasEditor.meshDrawableId(layerOrDrawableId: String) : String? {
    val puppet = preview ?: editSource ?: return null
    val rig = state.previewModel?.rig ?: return null
    val byLayer = puppet.drawables.firstOrNull { rig.ownLayerIdByDrawableId[it.id.raw] == layerOrDrawableId && it.mesh != null }
    if (byLayer != null) return byLayer.id.raw
    return puppet.drawables.firstOrNull { it.id.raw == layerOrDrawableId && it.mesh != null }?.id?.raw
}

// ---- The Edit session: every selected mesh is edited at once ----
