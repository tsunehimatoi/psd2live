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
 * Scales every brush size - paint, pencil, eraser, the deform and weight brushes - by the change in [brushScale]
 * since the last call, so the defaults suit a newly opened document and sizes the user picked keep their share
 * of it. Nothing happens with no document open.
 */
internal fun CanvasEditor.fitBrushesToDocumentImpl() {
    if (documentLongSide <= 0) return
    val scale = brushScale
    if (scale == brushScaleApplied) return
    val k = scale / brushScaleApplied
    val limit = brushSizeLimit
    paintBrushSize = (paintBrushSize * k).coerceIn(1f, limit)
    paintPencilSize = (paintPencilSize * k).coerceIn(1f, limit)
    paintEraserSize = (paintEraserSize * k).coerceIn(1f, limit)
    paintShapeSize = (paintShapeSize * k).coerceIn(1f, limit)
    paintBlurSize = (paintBlurSize * k).coerceIn(1f, limit)
    paintQuickSelectSize = (paintQuickSelectSize * k).coerceIn(1f, limit)
    radius = (radius * k).coerceIn(1f, limit)
    skeletonWeightRadius = (skeletonWeightRadius * k).coerceIn(1f, limit)
    brushScaleApplied = scale
}

internal fun CanvasEditor.switchBrushPresetDomain(nextTool: CanvasTool) {
    val nextDomain = brushPresetDomainOf(nextTool) ?: return
    if (nextDomain == activeBrushPresetDomain) return
    brushPresetsByDomain[activeBrushPresetDomain] = BrushPresetValues(
        radius = radius,
        strength = strength,
        hardness = hardness,
        brushShape = brushShape,
        brushFalloff = brushFalloff,
        brushAngle = brushAngle,
    )
    activeBrushPresetDomain = nextDomain
    val saved = brushPresetsByDomain[nextDomain] ?: when (nextDomain) {
        BrushPresetDomain.DEFORM -> BrushPresetValues(48f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
        BrushPresetDomain.WEIGHT -> BrushPresetValues(40f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
        BrushPresetDomain.GLUE -> BrushPresetValues(40f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
        BrushPresetDomain.SUBDIVIDE -> BrushPresetValues(36f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
        BrushPresetDomain.MESH_DELETE -> BrushPresetValues(28f, 0.5f, 0.35f, BrushShape.CIRCLE, BrushFalloff.SMOOTH, 0f)
    }
    radius = saved.radius
    strength = saved.strength
    hardness = saved.hardness
    brushShape = saved.brushShape
    brushFalloff = saved.brushFalloff
    brushAngle = saved.brushAngle
}

/**
 * Deferred in-edit ArtMesh pick when a press in Element Focus / EDIT mode misses edited mesh
 * vertices/edges/faces and lands on another ArtMesh. Cleared if the pointer drags past the
 * drag threshold (becoming a pure vertex marquee); executed on release if it was a genuine click.
 */
internal data class PendingEditObjectPick(
    /** Target ArtMesh layer to switch/add/remove, or null when this pending click is an empty-canvas click. */
    val layerId: String?,
    val shift: Boolean,
    val alt: Boolean,
    val startPos: Offset,
    val pressedAtMs: Long = 0L,
)

internal fun CanvasEditor.cycleBrushShapeImpl() {
    val entries = BrushShape.entries
    val next = (brushShape.ordinal + 1) % entries.size
    brushShape = entries[next]
}

/**
 * The meshes Edit / Simulate / Element Focus is editing: every selected layer that resolves to a mesh,
 * primary included, in selection order. Empty outside those modes, and when the primary target is a deformer.
 */
internal fun CanvasEditor.editMeshTargetsImpl(source: PuppetModel?) : List<CanvasTarget> {
    if (hierarchyMode != EditHierarchyMode.EDIT && hierarchyMode != EditHierarchyMode.SIMULATE && !inElementFocus) return emptyList()
    val primary = target(source) ?: return emptyList()
    if (primary.kind != "mesh") return emptyList()
    val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
    val found = layers.mapNotNull { layer -> target(source, layer, null)?.takeIf { it.kind == "mesh" } }.distinctBy { it.id }
    return found.ifEmpty { listOf(primary) }
}

/** Active layer IDs currently in the ArtMesh edit set (empty when a deformer is the active target). */
internal fun CanvasEditor.activeEditMeshLayerIdsImpl() : LinkedHashSet<String> {
    if (state.selectedDeformerId != null) return LinkedHashSet()
    return LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
}

/** Topmost non-edited ArtMesh under [pos], or null. */
internal fun CanvasEditor.hoveredOtherArtMeshLayer(pos: Offset, viewport: CanvasViewport) : String? {
    val editedLayers = activeEditMeshLayerIds()
    val topLayer = layerCandidates(pos, viewport).firstOrNull() ?: return null
    if (topLayer in editedLayers && state.selectedDeformerId == null) return null
    return topLayer.takeIf { target(model, it, null)?.kind == "mesh" }
}

/**
 * True when [pos] is genuinely over empty canvas — hitting no ArtMesh, no deformer badge/outline,
 * and (when a Warp Deformer is focused) outside that warp's screen-space bounds.
 */
internal fun CanvasEditor.isEmptyCanvasAt(pos: Offset, viewport: CanvasViewport) : Boolean {
    if (layerCandidates(pos, viewport).isNotEmpty()) return false
    if (deformerHitAt(pos, viewport) != null) return false
    val current = target()
    if (current != null && current.kind == "warp") {
        val pts = screen(current.geometry.points, current, viewport)
        if (pts.isNotEmpty()) {
            var minX = Float.POSITIVE_INFINITY; var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
            for (p in pts) {
                if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x
                if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y
            }
            if (pos.x in (minX - 8f)..(maxX + 8f) && pos.y in (minY - 8f)..(maxY + 8f)) return false
        }
    }
    return true
}

/**
 * Unified single-click empty-canvas escalation shared by Select and Deform Brush tools:
 * - Level 2 (Element Focus in DEFORM, or EDIT mesh mode) -> exit back to Level 1 (DEFORM Object Focus).
 * - Level 1 (Object Focus) -> clear active object/deformer selection.
 */
internal fun CanvasEditor.applyEmptyCanvasClick() {
    when {
        inElementFocus -> exitElementFocus()
        hierarchyMode == EditHierarchyMode.EDIT -> setHierarchyMode(EditHierarchyMode.DEFORM)
        inObjectFocus -> {
            deselectSkeleton()
            selection = emptyMap()
            selectedEdges = emptySet()
            selectedFaces = emptySet()
            activePath = null
            pathPoint = -1
            pathDragging = false
            frameAngle = 0f
            transformAnchor = null
            objects = emptySet()
            selectLayer(null)
            selectDeformer(null)
            hoveredPick = null
            notifyOverlayDraw()
        }
    }
}

/**
 * Resolves whether a press with a deform/weight brush landed on empty canvas (to exit edit mode or
 * clear Level-1 selection on short click) or on another ArtMesh (or an already-selected ArtMesh under
 * Alt when >1 mesh is active). Deferred until pointer release: a quick short-click executes the pick,
 * while holding longer than [BRUSH_CLICK_MAX_MS] or dragging past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX]
 * keeps sculpting the current target(s) without switching or exiting.
 */
internal fun CanvasEditor.resolvePendingArtMeshPick(
    pos: Offset,
    viewport: CanvasViewport,
    shift: Boolean,
    alt: Boolean,
    allowEmptyCanvas: Boolean,
    requireEditedMesh: Boolean,
    includeDeformerSwitch: Boolean,
    nowMs: Long = 0L,
) : PendingEditObjectPick? {
    val candidates = layerCandidates(pos, viewport)
    if (candidates.isEmpty()) {
        return if (allowEmptyCanvas && !shift && !alt && isEmptyCanvasAt(pos, viewport)) {
            PendingEditObjectPick(layerId = null, shift = false, alt = false, startPos = pos, pressedAtMs = nowMs)
        } else null
    }
    val editedLayers = activeEditMeshLayerIds()
    if (requireEditedMesh && (editedLayers.isEmpty() || target()?.kind != "mesh")) return null
    val topLayer = candidates.first()
    val topIsMesh = target(model, topLayer, null)?.kind == "mesh"
    val switchesToTop = topLayer !in editedLayers || (includeDeformerSwitch && state.selectedDeformerId != null)
    return when {
        shift && !alt -> if (topIsMesh && switchesToTop) {
            PendingEditObjectPick(topLayer, shift = true, alt = false, startPos = pos, pressedAtMs = nowMs)
        } else null
        alt && !shift -> if (editedLayers.size > 1) {
            candidates.firstOrNull { it in editedLayers }?.let { toRemove ->
                PendingEditObjectPick(toRemove, shift = false, alt = true, startPos = pos, pressedAtMs = nowMs)
            }
        } else null
        !shift && !alt && topIsMesh && switchesToTop ->
            PendingEditObjectPick(topLayer, shift = false, alt = false, startPos = pos, pressedAtMs = nowMs)
        else -> null
    }
}

internal fun CanvasEditor.applyPendingArtMeshPick(
    pending: PendingEditObjectPick,
    clearSkeleton: Boolean,
    requireEditedMesh: Boolean,
    includeDeformerSwitch: Boolean,
) {
    val layerId = pending.layerId
    if (layerId == null) {
        applyEmptyCanvasClick()
        return
    }
    val editedLayers = activeEditMeshLayerIds()
    if (requireEditedMesh && (editedLayers.isEmpty() || target()?.kind != "mesh")) return
    val needsSwitch = layerId !in editedLayers || (includeDeformerSwitch && state.selectedDeformerId != null)
    when {
        pending.shift && !pending.alt -> {
            if (needsSwitch) {
                if (clearSkeleton) deselectSkeleton()
                objects = if (editedLayers.isEmpty()) setOf(layerId) else editedLayers + layerId
                hoveredPick = null
                notifyOverlayDraw()
            }
        }
        pending.alt && !pending.shift -> {
            if (editedLayers.size > 1 && layerId in editedLayers) {
                val removedDrawableId = target(model, layerId, null)?.id
                if (removedDrawableId != null && removedDrawableId in selection) {
                    selection = selection - removedDrawableId
                }
                if (state.selectedLayerId == layerId) {
                    selectedEdges = emptySet()
                    selectedFaces = emptySet()
                    activePath = null
                    pathPoint = -1
                    pathDragging = false
                }
                objects = editedLayers - layerId
                hoveredPick = null
                notifyOverlayDraw()
            }
        }
        !pending.shift && !pending.alt -> {
            if (needsSwitch) {
                if (clearSkeleton) deselectSkeleton()
                selection = emptyMap()
                selectedEdges = emptySet()
                selectedFaces = emptySet()
                activePath = null
                pathPoint = -1
                pathDragging = false
                frameAngle = 0f
                transformAnchor = null
                objects = setOf(layerId)
                hoveredPick = null
                notifyOverlayDraw()
            }
        }
    }
}

internal fun CanvasEditor.resolvePendingBrushArtMeshPick(
    pos: Offset,
    viewport: CanvasViewport,
    shift: Boolean,
    alt: Boolean,
    ctrl: Boolean,
) : PendingEditObjectPick? {
    if (ctrl) return null
    val isDeformBrush = tool in DEFORM_BRUSH_TOOLS && !(tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN)
    val isWeightBrush = hierarchyMode == EditHierarchyMode.SIMULATE && tool in WEIGHT_TOOLS
    if (!isDeformBrush && !isWeightBrush) return null
    return resolvePendingArtMeshPick(
        pos = pos,
        viewport = viewport,
        shift = shift,
        alt = alt,
        allowEmptyCanvas = isDeformBrush,
        requireEditedMesh = false,
        includeDeformerSwitch = true,
        nowMs = gestureClockMs(),
    )
}

/** Executes a deferred short-click ArtMesh or empty-canvas pick for brush tools. */
internal fun CanvasEditor.applyPendingBrushArtMeshPick(pending: PendingEditObjectPick) =
    applyPendingArtMeshPick(pending, clearSkeleton = true, requireEditedMesh = false, includeDeformerSwitch = true)

/** Starts a deform brush stroke that was deferred while testing for a short-click ArtMesh switch. */
internal fun CanvasEditor.startDeferredDeformStroke(
    startPos: Offset,
    viewport: CanvasViewport,
    shift: Boolean,
    alt: Boolean,
    ctrl: Boolean,
) : Boolean {
    val source = editSource ?: run {
        dragging = false; targetAtPress = null; original = null; gestureState = null
        return false
    }
    if (pendingBrushUsesEditMeshes) {
        val targets = editMeshTargets(source)
        if (targets.isEmpty()) {
            dragging = false; targetAtPress = null; original = null; gestureState = null
            return false
        }
        if (isRigMode && snapDeformationToKeys &&
            snapEditTargetsToNearestKeys(targets.map { it.kind to it.id }) {
                if (dragging && tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
                    val latest = editSource ?: return@snapEditTargetsToNearestKeys
                    try { beginMeshStroke(startPos, viewport, latest) } catch (failure: Exception) {
                        endMeshStroke(); dragging = false; preview = null; gestureState = null
                        targetAtPress = null; original = null; error = failure.message
                    }
                }
            }
        ) return false
        return try {
            beginMeshStroke(startPos, viewport, source)
            true
        } catch (failure: Exception) {
            endMeshStroke(); dragging = false; preview = null; gestureState = null
            targetAtPress = null; original = null; error = failure.message
            false
        }
    }
    val editTarget = target(source) ?: run {
        dragging = false; targetAtPress = null; original = null; gestureState = null
        return false
    }
    val brushTargets = deformBrushTargets(source).ifEmpty { listOf(editTarget) }
    if (brushTargets.size == 1 && brushTargets[0].kind == "rotation") {
        dragging = false; activeBrushCenter = null; targetAtPress = null; original = null; gestureState = null
        error = io.github.psd2live.i18n.tr("editor.rotationBrush")
        return false
    }
    if (isRigMode && snapDeformationToKeys &&
        snapEditTargetsToNearestKeys(brushTargets.map { it.kind to it.id }) {
            if (dragging && tool in DEFORM_BRUSH_TOOLS && meshStroke == null) {
                val latest = editSource ?: return@snapEditTargetsToNearestKeys
                val latestTargets = deformBrushTargets(latest).ifEmpty { listOfNotNull(target(latest)) }
                if (latestTargets.isEmpty()) return@snapEditTargetsToNearestKeys
                targetAtPress = latestTargets.first()
                try { beginDeformStroke(startPos, viewport, latest, latestTargets, latestTargets.size > 1) } catch (failure: Exception) {
                    endMeshStroke(); dragging = false; preview = null; gestureState = null
                    targetAtPress = null; original = null; error = failure.message
                }
            }
        }
    ) return false
    targetAtPress = brushTargets.first()
    return try {
        beginDeformStroke(startPos, viewport, source, brushTargets, brushTargets.size > 1)
        true
    } catch (failure: Exception) {
        endMeshStroke(); dragging = false; preview = null; gestureState = null
        targetAtPress = null; original = null; error = failure.message
        false
    }
}

/**
 * Resolves whether a press in Element Focus or EDIT mode (that missed vertices/edges/faces of
 * the currently edited mesh(es)) landed on another ArtMesh (or an already-edited ArtMesh under
 * Alt when >1 mesh is edited).
 *
 * Does NOT mutate selection on pointer-down: the pick is deferred until pointer-release if the
 * user does not drag past [EDIT_OBJECT_PICK_DRAG_THRESHOLD_PX], so dragging always performs a
 * vertex marquee on the currently edited mesh(es) without switching to background parts.
 */
internal fun CanvasEditor.resolvePendingInEditArtMeshPick(
    pos: Offset,
    viewport: CanvasViewport,
    shift: Boolean,
    alt: Boolean,
    ctrl: Boolean,
) : PendingEditObjectPick? {
    if (ctrl || (!inElementFocus && hierarchyMode != EditHierarchyMode.EDIT)) return null
    if (tool != CanvasTool.SELECT && tool != CanvasTool.TRANSFORM) return null
    return resolvePendingArtMeshPick(
        pos = pos,
        viewport = viewport,
        shift = shift,
        alt = alt,
        allowEmptyCanvas = true,
        requireEditedMesh = true,
        includeDeformerSwitch = false,
    )
}

/** Executes a deferred in-edit ArtMesh or empty-canvas click action on pointer release when no drag occurred. */
internal fun CanvasEditor.applyPendingInEditArtMeshPick(pending: PendingEditObjectPick) =
    applyPendingArtMeshPick(pending, clearSkeleton = false, requireEditedMesh = true, includeDeformerSwitch = false)

/**
 * Whether the point tools act on the whole edit set. Edge and face modes stay on the primary mesh:
 * an edge or a face never spans two meshes.
 */
internal fun CanvasEditor.editsMeshes() : Boolean =
    (hierarchyMode == EditHierarchyMode.EDIT || (inElementFocus && objects.size > 1)) && elementMode == 0 && target()?.kind == "mesh"

/**
 * Whether a gesture edits rest meshes, whatever the element mode. Every such gesture moves a glued
 * point as the one point it is: edge and face picks stay on the primary mesh, but what they move
 * still carries the glued partners along.
 */
internal fun CanvasEditor.editsMeshGeometry() : Boolean =
    hierarchyMode == EditHierarchyMode.EDIT && target()?.kind == "mesh"

/** A mesh target for [drawableId], edited set or not; null when it is hidden or has no mesh. */
internal fun CanvasEditor.meshTarget(source: PuppetModel?, drawableId: String) : CanvasTarget? {
    val layer = layerIdForDrawable(drawableId) ?: return null
    return target(source, layer, null)?.takeIf { it.kind == "mesh" && it.id == drawableId }
}

/** The model's glued points, one group per point. */
internal fun CanvasEditor.weldGroupsImpl() : WeldGroups {
    val source = preview ?: editSource ?: return WeldGroups.EMPTY
    if (weldSource !== source.glues) {
        val counts = source.drawables.associate { it.id.raw to (it.mesh?.vertexCount ?: 0) }
        weldCached = WeldGroups.of(source.glues) { it.index in 0 until (counts[it.mesh] ?: 0) }
        weldSource = source.glues
    }
    return weldCached
}

/** [found] merged into the selection the way a click or a marquee merges it, glued points whole. */
internal fun CanvasEditor.mergedSelection(found: Map<String, Set<Int>>, add: Boolean, subtract: Boolean) : Map<String, Set<Int>> {
    val welds = weldGroups()
    val grown = welds.expand(found)
    val next = when {
        subtract -> selection.mapValues { (id, set) -> set - grown[id].orEmpty() }
        add -> (selection.keys + grown.keys).associateWith { selection[it].orEmpty() + grown[it].orEmpty() }
        else -> grown
    }
    return welds.expand(next).filterValues { it.isNotEmpty() }
}

/** The screen points of every edited mesh, keyed by drawable id, for picking and marquees. */
internal fun CanvasEditor.editScreens(viewport: CanvasViewport) : List<Pair<CanvasTarget, List<Offset>>> =
    editMeshTargets().map { it to screen(it.geometry.points, it, viewport) }

/** The edited vertex nearest [pos] within [reach] screen pixels. The primary mesh wins a tie. */
internal fun CanvasEditor.pickEditVertex(pos: Offset, viewport: CanvasViewport, reach: Float = 10f) : MeshVertex? {
    val primary = target()?.id
    val nearest = editScreens(viewport).mapNotNull { (t, points) ->
        points.indices.minByOrNull { (points[it] - pos).getDistance() }
            ?.let { i -> Triple(t.id, i, (points[i] - pos).getDistance()) }
            ?.takeIf { it.third <= reach }
    }
    val closest = nearest.minByOrNull { it.third } ?: return null
    // Overlapping meshes put points on top of each other; the one on the primary mesh wins a near tie.
    val chosen = nearest.firstOrNull { it.first == primary && it.third <= closest.third + 0.5f } ?: closest
    return MeshVertex(chosen.first, chosen.second)
}

/** Every edited vertex whose screen point [inside] accepts, per mesh. */
internal fun CanvasEditor.editVerticesWhere(viewport: CanvasViewport, inside: (Offset) -> Boolean) : Map<String, Set<Int>> =
    editScreens(viewport).associate { (t, points) -> t.id to points.indices.filterTo(LinkedHashSet()) { inside(points[it]) } }
        .filterValues { it.isNotEmpty() }

/**
 * Moves the primary to [drawableId]'s layer within the same edit set. The vertex selection stays: the
 * set did not change, only which mesh the single-mesh tools (knife, paths, edges) act on.
 */
internal fun CanvasEditor.makePrimary(drawableId: String) {
    val layer = layerIdForDrawable(drawableId) ?: return
    if (state.selectedLayerId == layer || layer !in objects) return
    viewModel.updateCanvasPresentation(workspaceId, canvasId, CanvasMode.EDIT) { it.copy(selectedLayerId = layer) }
}

/** Transform selections also include the unselected members of their welded points. */
internal fun CanvasEditor.strokeTargets(source: PuppetModel?) : List<CanvasTarget> {
    val edited = editMeshTargets(source)
    val ids = edited.mapTo(LinkedHashSet()) { it.id }
    val partners = LinkedHashSet<String>()
    for (group in weldGroups().groups) {
        if (group.none { it.mesh in ids }) continue
        group.forEach { if (it.mesh !in ids) partners += it.mesh }
    }
    return edited + partners.mapNotNull { meshTarget(source, it) }
}

internal fun CanvasEditor.keepWeldsTogether(targets: List<CanvasTarget>, worlds: List<FloatArray>, moved: List<MutableSet<Int>>) =
    CanvasDeformStroke.keepWeldsTogether(targets.map { it.id }, targets.map { it.count }, worlds, moved, model.glues)

/** Freeze canvas pose, destination coordinates and vertex selection independently of the viewport. */
internal fun CanvasEditor.deformStrokeRequest(source: PuppetModel, targets: List<CanvasTarget>, editedSet: Boolean) : CanvasDeformStroke.Request {
    val capturedPose = pose.toMap()
    val selected = editedSet && selection.values.any { it.isNotEmpty() }
    return CanvasDeformStroke.Request(
        CanvasDeformStroke.Action.valueOf(tool.name),
        if (hierarchyMode == EditHierarchyMode.EDIT) CanvasDeformStroke.Mode.EDIT else CanvasDeformStroke.Mode.DEFORM,
        targets.map { target ->
            val geometry = RigGeometryTools.geometry(source, target.kind, target.id, capturedPose)
            val key = canvasDeformationCoordinate(source, geometry.axes, capturedPose, deformationParameters)
            val allowed = if (editedSet) (if (selected) selection[target.id].orEmpty().toSet() else null)
                else vertices.takeIf { it.isNotEmpty() }?.toSet()
            CanvasDeformStroke.Target(target.kind, target.id, key, allowed)
        }, capturedPose, weightTip(), strength, connectedOnly, shrinkAtPress)
}

/** All mesh targets that a deform brush (`BRUSH`, `SMOOTH`, `INFLATE`) acts on simultaneously. */
internal fun CanvasEditor.deformBrushTargets(source: PuppetModel = preview ?: editSource ?: model) : List<CanvasTarget> {
    if (editsMeshes()) return editMeshTargets(source)
    if (isRigMode && state.selectedDeformerId == null && objects.size > 1) {
        val layers = LinkedHashSet(objects).apply { state.selectedLayerId?.let(::add) }
        val multi = layers.mapNotNull { target(source, it, null)?.takeIf { t -> t.kind == "mesh" } }.distinctBy { it.id }
        if (multi.isNotEmpty()) return multi
    }
    return listOfNotNull(target(source)?.takeIf { it.kind != "rotation" })
}

internal fun CanvasEditor.brushPreviewWeightsImpl(viewport: CanvasViewport) : Map<String, FloatArray> {
    val center = cursor ?: return emptyMap()
    val source = editSource ?: return emptyMap()
    val targets = deformBrushTargets(source)
    val edited = editsMeshes() || targets.size > 1
    if (targets.isEmpty() || tool !in DEFORM_BRUSH_TOOLS) return emptyMap()
    return try {
        CanvasDeformStroke.begin(source, deformStrokeRequest(source, targets, edited),
            CanvasDeformStroke.Sample(weightCanvasPoint(center, viewport))).weights.mapKeys { it.key.substringAfter(':') }
    } catch (_: IllegalArgumentException) { emptyMap() }
}

/**
 * What a deform brush pressed at the pointer would move, for the hover preview, by target id: nothing while a
 * stroke is in hand or the tip is being retuned, which show their own. Kept while nothing it reads changes, as
 * the overlay asks on every frame.
 */
internal fun CanvasEditor.brushHoverReachImpl(viewport: CanvasViewport) : Map<String, FloatArray> {
    if (tool !in DEFORM_BRUSH_TOOLS || (tool == CanvasTool.INFLATE && inflateMode == InflateMode.PIN) || dragging || adjustingBrush || meshStroke != null || cursor == null) return emptyMap()
    val key = listOf(cursor, viewport, editSource, pose, radius, hardness, brushShape, brushAngle,
        brushAspect, brushFalloff, strength, connectedOnly, tool, hierarchyMode, focusLevel, objects, selection, vertices, target()?.id)
    if (key != hoverReachKey) {
        hoverReach = runCatching { brushPreviewWeights(viewport) }.getOrDefault(emptyMap()).filterValues { w -> w.any { it > 0.0001f } }
        hoverReachKey = key
    }
    return hoverReach
}

internal fun CanvasEditor.beginDeformStroke(pos: Offset, viewport: CanvasViewport, source: PuppetModel, targets: List<CanvasTarget>, editedSet: Boolean) {
    val session = CanvasDeformStroke.begin(source, deformStrokeRequest(source, targets, editedSet),
        CanvasDeformStroke.Sample(weightCanvasPoint(pos, viewport)))
    meshStroke = session
    activeMeshBrushWeights = if ((editedSet || targets.size > 1) && tool == CanvasTool.BRUSH) session.weights.mapKeys { it.key.substringAfter(':') } else emptyMap()
    activeBrushWeights = if (!editedSet && targets.size == 1 && tool == CanvasTool.BRUSH) session.weights[targets.first().let { "${it.kind}:${it.id}" }] else null
    activeBrushCenter = pos
    original = source
    dragging = true
}

internal fun CanvasEditor.beginMeshStroke(pos: Offset, viewport: CanvasViewport, source: PuppetModel) =
    beginDeformStroke(pos, viewport, source, editMeshTargets(source), true)

internal fun CanvasEditor.moveMeshStroke(pos: Offset, viewport: CanvasViewport, shift: Boolean, ctrl: Boolean) {
    val session = meshStroke ?: return
    preview = session.stepLive(CanvasDeformStroke.Sample(weightCanvasPoint(pos, viewport),
        smooth = session.request.action == CanvasDeformStroke.Action.BRUSH && shift, preserveChildren = ctrl))
    previous = pos
}

internal fun CanvasEditor.finishDeformStroke() {
    val session = meshStroke ?: return
    val expected = gestureState
    val changed = moved && session.commands.isNotEmpty() && session.capturedSamples().size > 1
    meshStroke = null; dragging = false; ctrlAtPress = false
    activeMeshBrushWeights = emptyMap(); activeBrushWeights = null; activeBrushCenter = null
    pending = null; pendingObjects = emptyList(); objectTargets = emptyList(); targetAtPress = null; original = null
    if (!changed || expected == null) {
        session.cancel(); preview = null; gestureState = null; endTransformBox()
        return
    }
    val operation = io.github.psd2live.application.WorkspaceCanvasDeformEdits.operation(session, capturedCorrectionMode ?: geometryCorrectionMode, effectiveEditStage)
    busy = true; error = null
    viewModel.saveDocumentEdits(expected, "Deformed canvas geometry", listOf(operation)) { failure ->
        busy = false; preview = null; gestureState = null; error = failure
        if (failure == null) advanceAfterStageCursor()
        endTransformBox()
    }
}

internal fun CanvasEditor.endMeshStroke() {
    meshStroke?.cancel(); meshStroke = null
    activeMeshBrushWeights = emptyMap()
}

// ─── Inflate/Deflate Fixed-Point Radial Pin (InflateMode.PIN) ───────────────

/**
 * Starts the Photoshop-style Alt + right-drag brush gesture. Returns false when the active tool has no brush
 * parameters, so the caller leaves the event unhandled. Both values are recomputed from the press anchor on
 * every move, so dragging past a clamp and back re-enters smoothly instead of sticking.
 */
internal fun CanvasEditor.beginBrushAdjustImpl(pos: Offset, shift: Boolean) : Boolean {
    if (adjustingBrush || dragging) return false
    val painting = paintBrushActive
    val meshEraser = tool == CanvasTool.MESH_DELETE && meshDeleteSubTool == MeshDeleteSubTool.ERASER
    if (!painting && !meshEraser && tool != CanvasTool.BRUSH && tool != CanvasTool.SMOOTH && tool != CanvasTool.INFLATE &&
        tool != CanvasTool.SUBDIVIDE && tool != CanvasTool.BRUSH_SELECT && tool != CanvasTool.GLUE &&
        tool != CanvasTool.WEIGHT_PAINT && tool != CanvasTool.SIM_COLLISION_PAINT && tool != CanvasTool.SIM_TEXTURE_DIRECTION
    ) return false
    adjustingBrush = true
    brushAxis = when {
        // A paint tip has no angle, so Shift latches its third parameter - the opacity - instead,
        // which is the same pairing Photoshop uses for its Shift + right-drag.
        painting && shift -> BrushAdjustAxis.OPACITY
        painting -> null
        meshEraser -> BrushAdjustAxis.RADIUS
        tool == CanvasTool.SUBDIVIDE || tool == CanvasTool.BRUSH_SELECT || tool == CanvasTool.GLUE ||
            tool == CanvasTool.SIM_COLLISION_PAINT || tool == CanvasTool.SIM_TEXTURE_DIRECTION -> null
        shift && brushShape != BrushShape.CIRCLE -> BrushAdjustAxis.ANGLE
        else -> null
    }
    brushAnchor = pos
    brushRadiusAtStart = when (tool) {
        CanvasTool.SIM_COLLISION_PAINT -> simCollisionPaintTool.brushRadius
        CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.brushRadius
        else -> radius
    }
    brushHardnessAtStart = if (tool == CanvasTool.SIM_COLLISION_PAINT) simCollisionPaintTool.brushStrength else hardness
    brushAngleAtStart = brushAngle
    paintSizeAtStart = paintSize
    paintHardnessAtStart = paintHardness
    paintOpacityAtStart = paintOpacity
    // Freeze the outline at the press point, and pin the ring colour with it: the viewport stops calling
    // move() for the duration, so nothing else refreshes either. The size change is then judged against
    // fixed artwork instead of an outline sliding along under the cursor.
    cursor = pos
    shrinks = inflateInvert
    return true
}

/**
 * Applies the drag to whichever parameter the gesture latched onto. The axis is decided once, from the
 * first movement past [BRUSH_AXIS_LOCK_PX], so radius and hardness are never adjusted together and a
 * mostly-horizontal drag cannot nudge hardness by accident.
 */
internal fun CanvasEditor.updateBrushAdjustImpl(pos: Offset) {
    if (!adjustingBrush) return
    val dx = pos.x - brushAnchor.x
    val dy = pos.y - brushAnchor.y
    if (brushAxis == null) {
        val ax = abs(dx); val ay = abs(dy)
        val travel = max(ax, ay)
        if (travel < BRUSH_AXIS_LOCK_PX) return
        // A diagonal start waits until one direction clearly dominates; only a long diagonal drag is
        // settled by the larger component.
        val clear = ax >= ay * BRUSH_AXIS_DOMINANCE || ay >= ax * BRUSH_AXIS_DOMINANCE
        if (!clear && travel < BRUSH_AXIS_FORCE_PX) return
        brushAxis = if (ax >= ay) BrushAdjustAxis.RADIUS else BrushAdjustAxis.HARDNESS
        // The adjustment starts from where the axis was decided, so the travel spent deciding does not
        // land as a jump.
        brushAnchor = pos
        return
    }
    if (paintBrushActive) {
        when (brushAxis) {
            BrushAdjustAxis.RADIUS -> paintSize = (paintSizeAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(1f, brushSizeLimit)
            BrushAdjustAxis.HARDNESS -> paintHardness = (paintHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0f, 1f)
            BrushAdjustAxis.OPACITY -> paintOpacity = (paintOpacityAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0.01f, 1f)
            BrushAdjustAxis.ANGLE, null -> Unit
        }
        return
    }
    if (tool == CanvasTool.SIM_COLLISION_PAINT) {
        when (brushAxis) {
            BrushAdjustAxis.RADIUS -> {
                simCollisionPaintTool.brushRadius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(8f, 180f)
                simCollisionPaintTool.hover(cursor ?: brushAnchor)
            }
            BrushAdjustAxis.HARDNESS -> {
                simCollisionPaintTool.brushStrength = (brushHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX).coerceIn(0.05f, 1f)
            }
            else -> Unit
        }
        return
    }
    if (tool == CanvasTool.SIM_TEXTURE_DIRECTION) {
        if (brushAxis == BrushAdjustAxis.RADIUS) {
            simTextureDirectionTool.brushRadius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(8f, 180f)
            simTextureDirectionTool.hover(cursor ?: brushAnchor)
        }
        return
    }
    when (brushAxis) {
        BrushAdjustAxis.RADIUS -> radius = (brushRadiusAtStart * 1.2f.pow(dx / BRUSH_RADIUS_STEP_PX)).coerceIn(4f, brushSizeLimit)
        BrushAdjustAxis.HARDNESS -> hardness = (brushHardnessAtStart + dy / BRUSH_HARDNESS_SPAN_PX * 0.95f).coerceIn(0f, 0.95f)
        BrushAdjustAxis.ANGLE -> brushAngle = (brushAngleAtStart + dx * 0.75f).mod(360f)
        BrushAdjustAxis.OPACITY, null -> Unit
    }
}

/** Ends the gesture; [cancel] restores the values captured at press (Esc, tool switch, focus loss). */
internal fun CanvasEditor.endBrushAdjustImpl(cancel: Boolean) {
    if (!adjustingBrush) return
    adjustingBrush = false
    brushAxis = null
    if (cancel) {
        when (tool) {
            CanvasTool.SIM_COLLISION_PAINT -> {
                simCollisionPaintTool.brushRadius = brushRadiusAtStart
                simCollisionPaintTool.brushStrength = brushHardnessAtStart
            }
            CanvasTool.SIM_TEXTURE_DIRECTION -> simTextureDirectionTool.brushRadius = brushRadiusAtStart
            else -> {
                radius = brushRadiusAtStart
                hardness = brushHardnessAtStart
                brushAngle = brushAngleAtStart
            }
        }
        paintSize = paintSizeAtStart
        paintHardness = paintHardnessAtStart
        paintOpacity = paintOpacityAtStart
    }
}
