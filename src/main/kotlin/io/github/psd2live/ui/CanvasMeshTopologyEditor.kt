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

/** Activates either [CanvasTool.MESH_POINT] (Add/Connect) or [CanvasTool.MESH_KNIFE] (Knife Cut). */
internal fun CanvasEditor.selectMeshPointModeImpl(mode: MeshPointMode) {
    meshPointMode = mode
    activateTool(if (mode == MeshPointMode.LINE) CanvasTool.MESH_KNIFE else CanvasTool.MESH_POINT)
}

internal fun CanvasEditor.undoDraftPointImpl() {
    if (busy) return
    if (knifing) {
        knifeInput?.dropLast()
        knifeDraft = knifeDraft.dropLast(1)
        if (knifeDraft.isEmpty()) knifeInput = null
    } else if (drawingPath) {
        pathInput?.dropLast()
        draft = draft.dropLast(1)
        if (draft.isEmpty()) pathInput = null
    }
    error = null
}

/**
 * Runs a topology op on the mesh selection.
 *
 * The selection afterwards is "what the op made", which the op knows and the journal does not carry -
 * a [io.github.psd2live.rig.edit.TopologyOpResult] has no way back through a persisted JSON command. So the op is
 * built here first, against the same mesh the reducer will read, and its result picks the selection
 * and marks the provisional fill. It is a pure function, so the answer the reducer computes is the
 * same one; see CanvasTopology.
 */
internal fun CanvasEditor.topologyImpl(action: String, picked: Set<Int>?, edges: Set<MeshElement.Edge>, anchors: List<MeshRefinementOps.KnifeAnchor>, select: Set<Int>?, precomputedOutcome: io.github.psd2live.rig.edit.TopologyOpResult?) {
    val t = target() ?: return
    if (t.kind != "mesh" || !editable) return
    gestureState = null
    // Vertex-wise actions run on every edited mesh with a selection, as one history step. Merge and
    // connect join vertices of one mesh, and brushed edges belong to the primary, so those stay there.
    if (picked == null && editsMeshes() && edges.isEmpty() &&
        action in setOf("delete", "duplicate", "subdivide", "split")
    ) {
        val meshes = editMeshTargets().filter { selection[it.id].orEmpty().isNotEmpty() }
        if (meshes.size > 1 || meshes.singleOrNull()?.id?.let { it != t.id } == true) {
            commitBatch(meshes.map { mesh ->
                buildJsonObject {
                    put("op", "canvas_topology"); put("id", mesh.id); put("action", action)
                    put("vertices", JsonArray(selection.getValue(mesh.id).sorted().map(::JsonPrimitive)))
                }
            }) {
                selection = emptyMap()
                selectedEdges = emptySet(); selectedFaces = emptySet(); topologyFills = null
            }
            return
        }
    }
    val selected = picked ?: vertices
    val chosenEdges = if (edges.isNotEmpty()) edges else if (action == "delete_edges") {
        // Only edges picked as edges: a vertex or face selection does not name the edges to delete.
        if (elementMode == 1) selectedEdges else emptySet()
    } else if (action in setOf("subdivide", "split")) {
        when (elementMode) {
            1 -> selectedEdges
            2 -> selectedFaces.flatMapTo(LinkedHashSet()) { face ->
                if (face in 0 until t.indices.size / 3) MeshTopology.edgesOfTriangle(t.indices, face) else emptyList()
            }
            else -> emptySet()
        }
    } else emptySet()
    // Against state.previewModel, which is what commitBatch compiles against - not `model`, which
    // prefers the in-flight `preview` and would disagree with the reducer mid-drag.
    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
    // The pre-check runs here, on the UI thread, so a mesh too large to answer at once skips it: the reducer still
    // refuses what does not apply, and the selection afterwards is simply empty.
    val source = editSource
    val prejudged = precomputedOutcome != null || (mesh != null && (action !in MANUAL_TOPOLOGY || mesh.triangleCount <= PREJUDGE_TRIANGLES))
    val outcome = precomputedOutcome ?: if (!prejudged || mesh == null) null else runCatching {
        CanvasTopology.build(mesh, action, selected, anchors, chosenEdges) { source?.let { CanvasTopology.shapes(it, DrawableId(t.id)) } ?: MeshShapes() }
    }.getOrNull()
    // Refused before it is sent, so the notice names the op instead of the reducer's failure.
    if (prejudged && outcome == null && action in MANUAL_TOPOLOGY) {
        error = tr(CanvasTopology.refusalKey(requireNotNull(mesh), action, selected))
        return
    }
    commitBatch(listOf(buildJsonObject { put("op", "canvas_topology"); put("id", t.id); put("action", action); put("vertices", JsonArray(selected.map(::JsonPrimitive)))
        if (chosenEdges.isNotEmpty()) put("edges", JsonArray(chosenEdges.map { JsonArray(listOf(JsonPrimitive(it.endpointLow), JsonPrimitive(it.endpointHigh))) }))
        if (anchors.isNotEmpty()) put("anchors", CanvasTopology.encodeAnchors(anchors)) })) {
        vertices = select ?: CanvasTopology.selectedVertices(outcome)
        selectedEdges = emptySet(); selectedFaces = emptySet()
        topologyFills = null
    }
}

/** Where a point-tool or knife press lands: on a vertex, on an edge (with its rest-space point), or free in rest space. */
internal sealed interface PointSpot {
    data class Vertex(val index: Int) : PointSpot
    data class Edge(val edge: MeshElement.Edge, val rest: MeshRefinementOps.KnifeAnchor.AtPoint) : PointSpot
    data class Free(val rest: MeshRefinementOps.KnifeAnchor.AtPoint) : PointSpot
}

/**
 * Resolves [pos] through screen-space snapping: a vertex within [knifeSnapRadius] wins, then an edge,
 * else a free rest-space point. Shared by the point tool and the knife tool so both honor identical snap geometry.
 */
internal fun CanvasEditor.resolveMeshSpot(
    pos: Offset,
    t: CanvasTarget,
    viewport: CanvasViewport,
    updateHover: Boolean = false,
    bypassSnap: Boolean = false,
) : PointSpot {
    val points = screen(t.geometry.points, t, viewport)
    val geometry = t.geometry.base
    fun mark(at: Offset, kind: String?) { if (updateHover) { knifeHover = at; knifeSnapKind = kind } }
    if (!bypassSnap) {
        val nearest = points.indices.minByOrNull { (points[it] - pos).getDistance() }
        if (nearest != null && (points[nearest] - pos).getDistance() <= knifeSnapRadius) {
            mark(points[nearest], "vertex")
            return PointSpot.Vertex(nearest)
        }
        val edge = MeshTopology.uniqueEdges(t.indices).map { edge ->
            val a = points[edge.endpointLow]; val b = points[edge.endpointHigh]
            val fraction = CanvasGestureGeometry.project(pos, a, b)
            Triple(edge, fraction, a + (b - a) * fraction)
        }.minByOrNull { (it.third - pos).getDistance() }
        if (edge != null && (edge.third - pos).getDistance() <= knifeSnapRadius) {
            mark(edge.third, "edge")
            val a = edge.first.endpointLow * 2; val b = edge.first.endpointHigh * 2
            return PointSpot.Edge(
                edge.first,
                MeshRefinementOps.KnifeAnchor.AtPoint(
                    geometry[a] + (geometry[b] - geometry[a]) * edge.second,
                    geometry[a + 1] + (geometry[b + 1] - geometry[a + 1]) * edge.second,
                ),
            )
        }
    }
    mark(pos, null)
    val (x, y) = local(pos, t, viewport)
    val rest = runCatching { DeformPathTools.bind(t.geometry.points, t.indices, x, y).position(t.geometry.base) }.getOrElse { x to y }
    return PointSpot.Free(MeshRefinementOps.KnifeAnchor.AtPoint(rest.first, rest.second))
}

internal fun CanvasEditor.pointSpot(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, hover: Boolean = false) : PointSpot =
    resolveMeshSpot(pos, t, viewport, updateHover = hover, bypassSnap = false)

internal fun CanvasEditor.collectMeshEraserHits(
    from: Offset,
    to: Offset,
    t: CanvasTarget,
    viewport: CanvasViewport,
    mesh: DrawableMesh?,
) : Pair<Set<Int>, Set<MeshElement.Edge>> {
    val r = (radius * viewport.scale).toFloat()
    val pts = screen(t.geometry.points, t, viewport)
    val verts = if (from == to) {
        pts.indices.filterTo(LinkedHashSet()) { (pts[it] - to).getDistance() <= r }
    } else {
        pts.indices.filterTo(LinkedHashSet()) { idx -> distanceToSegment(pts[idx], from, to) <= r }
    }
    val roles = mesh?.let { MeshMeshingOps.classifyEdges(it.indices, it.meshing) }.orEmpty()
    val edges = edgesWithin(from, to, t, viewport).filterTo(LinkedHashSet()) { e ->
        val role = roles[e]
        role == MeshEdgeRole.USER || role == MeshEdgeRole.SUPPORT || role == MeshEdgeRole.BOUNDARY
    }
    return verts to edges
}

/** [pos] reflected across the vertical centre line of the mesh as it is shown, for the point tool's mirror option. */
internal fun CanvasEditor.mirrored(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) : Offset {
    val points = screen(t.geometry.points, t, viewport)
    val axis = ((points.minOfOrNull { it.x } ?: pos.x) + (points.maxOfOrNull { it.x } ?: pos.x)) / 2f
    return Offset(2f * axis - pos.x, pos.y)
}

internal fun CanvasEditor.wouldCrossSolidEdge(mesh: DrawableMesh, t: CanvasTarget, viewport: CanvasViewport, fromVertex: Int, toScreen: Offset) : Boolean {
    val pts = screen(t.geometry.points, t, viewport)
    val a = pts.getOrNull(fromVertex) ?: return false
    val roles = MeshMeshingOps.classifyEdges(mesh.indices, mesh.meshing)
    fun orient(p: Offset, q: Offset, r: Offset): Float = (q.x - p.x) * (r.y - p.y) - (q.y - p.y) * (r.x - p.x)
    for ((edge, role) in roles) {
        if (role != MeshEdgeRole.BOUNDARY && role != MeshEdgeRole.USER) continue
        if (edge.endpointLow == fromVertex || edge.endpointHigh == fromVertex) continue
        val c = pts.getOrNull(edge.endpointLow) ?: continue
        val d = pts.getOrNull(edge.endpointHigh) ?: continue
        val o1 = orient(a, toScreen, c); val o2 = orient(a, toScreen, d)
        val o3 = orient(c, d, a); val o4 = orient(c, d, toScreen)
        if (((o1 > 1e-3f && o2 < -1e-3f) || (o1 < -1e-3f && o2 > 1e-3f)) &&
            ((o3 > 1e-3f && o4 < -1e-3f) || (o3 < -1e-3f && o4 > 1e-3f))
        ) return true
    }
    return false
}

internal fun CanvasEditor.hoverMeshAdd(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
    val spot = pointSpot(pos, t, viewport, hover = true)
    meshAddHoveredEdge = (spot as? PointSpot.Edge)?.edge
    val activeChain = if (meshAddChainDrawableId == t.id) meshAddChainVertex else null
    val origin = meshAddDragStartVertex ?: if (meshAddAutoChain) activeChain else null
    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
    val hoverPt = knifeHover ?: pos
    meshAddPreviewBlocked = origin != null && mesh != null && origin in 0 until mesh.vertexCount &&
        (spot !is PointSpot.Vertex || spot.index != origin) &&
        wouldCrossSolidEdge(mesh, t, viewport, origin, hoverPt)
}

internal fun CanvasEditor.hoverMeshDelete(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
    if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) {
        meshDeleteHoveredVertex = null; meshDeleteHoveredEdge = null; meshDeleteHoveredEdgeRole = null
        val (verts, edges) = collectMeshEraserHits(pos, pos, t, viewport, mesh)
        meshEraserVertices = verts
        meshEraserEdges = edges
        return
    }
    meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
    val spot = pointSpot(pos, t, viewport, hover = true)
    when (spot) {
        is PointSpot.Vertex -> {
            meshDeleteHoveredVertex = spot.index
            meshDeleteHoveredEdge = null
            meshDeleteHoveredEdgeRole = null
        }
        is PointSpot.Edge -> {
            meshDeleteHoveredVertex = null
            meshDeleteHoveredEdge = spot.edge
            meshDeleteHoveredEdgeRole = mesh?.let { MeshMeshingOps.classifyEdges(it.indices, it.meshing)[spot.edge] }
        }
        is PointSpot.Free -> {
            meshDeleteHoveredVertex = null
            meshDeleteHoveredEdge = null
            meshDeleteHoveredEdgeRole = null
        }
    }
}

/** Auto-Reconnect: preserves Boundary + all User solid edges and retriangulates Automatic edges cleanly. */
internal fun CanvasEditor.reconnectMeshImpl() {
    topology("reconnect", picked = emptySet())
}

internal fun CanvasEditor.pressMeshPoint(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) {
    val spot = pointSpot(pos, t, viewport)
    val twin = if (pointMirror) pointSpot(mirrored(pos, t, viewport), t, viewport) else null
    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
    // Validate stale chain vertex index / drawable switch against current mesh.
    if (meshAddChainDrawableId != t.id || (mesh != null && meshAddChainVertex != null && meshAddChainVertex!! !in 0 until mesh.vertexCount)) {
        meshAddChainVertex = null
        meshAddChainDrawableId = null
    }
    when {
        // Alt+Click: quick Cubism-style delete without leaving Add/Connect tool.
        alt && spot is PointSpot.Vertex -> {
            val removed = setOf(spot.index) + setOfNotNull((twin as? PointSpot.Vertex)?.index)
            meshAddChainVertex = null
            meshAddChainDrawableId = null
            topology("delete", picked = removed)
        }
        alt && spot is PointSpot.Edge -> {
            val edges = setOf(spot.edge) + setOfNotNull((twin as? PointSpot.Edge)?.edge)
            topology("release_edges", picked = emptySet(), edges = edges)
        }
        alt -> Unit
        // Ctrl+Click on an existing edge: lock DASHED automatic edge straight into a SOLID User edge.
        ctrl && spot is PointSpot.Edge -> {
            topology("constrain_edge", picked = setOf(spot.edge.endpointLow, spot.edge.endpointHigh), select = emptySet())
        }
        // Press on an existing vertex: start live edge-drag (or click to chain/anchor on release).
        spot is PointSpot.Vertex -> {
            meshAddDragStartVertex = spot.index
            meshAddDragCurrent = pos
            meshAddPressPos = pos
            meshAddPressShift = shift
            meshAddPressCtrl = ctrl
            meshAddDragMoved = false
            targetAtPress = t; original = model; dragging = true
            vertices = setOf(spot.index)
            selectedEdges = emptySet(); selectedFaces = emptySet()
        }
        // Click on an existing edge or open canvas: either chain from meshAddChainVertex or place standalone vertex.
        else -> {
            val chainFrom = if (!ctrl && meshAddAutoChain) meshAddChainVertex else null
            val restPt = when (spot) {
                is PointSpot.Edge -> spot.rest
                is PointSpot.Free -> spot.rest
                is PointSpot.Vertex -> return
            }
            if (chainFrom != null && !pointMirror) {
                val keepHub = shift
                val outcome = mesh?.let { runCatching {
                    CanvasTopology.build(it, "insert_connected", setOf(chainFrom), listOf(restPt)) {
                        editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                    }
                }.getOrNull() }
                val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
                topology("insert_connected", picked = setOf(chainFrom), anchors = listOf(restPt), select = newV?.let(::setOf), precomputedOutcome = outcome)
                if (newV != null) {
                    meshAddChainVertex = if (keepHub) chainFrom else newV
                    meshAddChainDrawableId = t.id
                }
            } else {
                val twinAnchor = when (twin) {
                    is PointSpot.Edge -> twin.rest
                    is PointSpot.Free -> twin.rest
                    else -> null
                }
                val anchors = listOfNotNull(restPt, twinAnchor)
                val outcome = mesh?.let { runCatching {
                    CanvasTopology.build(it, "add_points", emptySet(), anchors) {
                        editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                    }
                }.getOrNull() }
                val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
                topology("add_points", picked = emptySet(), anchors = anchors, select = newV?.let(::setOf), precomputedOutcome = outcome)
                if (newV != null) {
                    meshAddChainVertex = newV
                    meshAddChainDrawableId = t.id
                }
            }
        }
    }
}

internal fun CanvasEditor.releaseMeshAdd(viewport: CanvasViewport) {
    val startV = meshAddDragStartVertex ?: return
    val endPos = meshAddDragCurrent ?: meshAddPressPos
    val movedDrag = meshAddDragMoved
    val shift = meshAddPressShift
    val ctrl = meshAddPressCtrl
    val t = targetAtPress ?: target()
    meshAddDragStartVertex = null
    meshAddDragCurrent = null
    meshAddPreviewBlocked = false
    meshAddDragMoved = false
    dragging = false
    targetAtPress = null; original = null
    if (t == null || t.kind != "mesh" || !editable) return

    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh
    if (!movedDrag) {
        // Clicked vertex `startV` without dragging: chain-connect if auto-chain active, else set chain start.
        val prev = if (meshAddChainDrawableId == t.id) meshAddChainVertex else null
        if (!ctrl && meshAddAutoChain && prev != null && prev != startV) {
            topology("constrain_edge", picked = setOf(prev, startV), select = setOf(if (shift) prev else startV))
            meshAddChainVertex = if (shift) prev else startV
            meshAddChainDrawableId = t.id
        } else {
            meshAddChainVertex = startV
            meshAddChainDrawableId = t.id
            vertices = setOf(startV)
        }
        return
    }

    // Dragged from vertex `startV` to `endPos`: establish a SOLID User edge!
    val endSpot = pointSpot(endPos, t, viewport)
    when (endSpot) {
        is PointSpot.Vertex -> {
            if (endSpot.index == startV) return
            topology("constrain_edge", picked = setOf(startV, endSpot.index), select = setOf(if (shift) startV else endSpot.index))
            meshAddChainVertex = if (shift) startV else endSpot.index
            meshAddChainDrawableId = t.id
        }
        is PointSpot.Edge, is PointSpot.Free -> {
            val restPt = if (endSpot is PointSpot.Edge) endSpot.rest else (endSpot as PointSpot.Free).rest
            val outcome = mesh?.let { runCatching {
                CanvasTopology.build(it, "insert_connected", setOf(startV), listOf(restPt)) {
                    editSource?.let { s -> CanvasTopology.shapes(s, DrawableId(t.id)) } ?: MeshShapes()
                }
            }.getOrNull() }
            val newV = outcome?.newElements?.filterIsInstance<MeshElement.Vertex>()?.firstOrNull()?.index
            topology("insert_connected", picked = setOf(startV), anchors = listOf(restPt), select = newV?.let(::setOf), precomputedOutcome = outcome)
            if (newV != null) {
                meshAddChainVertex = if (shift) startV else newV
                meshAddChainDrawableId = t.id
            }
        }
    }
}

internal fun CanvasEditor.pressMeshDelete(pos: Offset, t: CanvasTarget, viewport: CanvasViewport) {
    val mesh = editSource?.drawables?.firstOrNull { it.id.raw == t.id }?.mesh ?: return
    if (meshDeleteSubTool == MeshDeleteSubTool.ERASER) {
        targetAtPress = t; original = model; dragging = true; meshErasing = true
        val (verts, edges) = collectMeshEraserHits(pos, pos, t, viewport, mesh)
        meshEraserVertices = verts
        meshEraserEdges = edges
        return
    }
    val spot = pointSpot(pos, t, viewport)
    meshDeletePressPos = pos
    meshDeleteClickPending = true
    meshDeletePressVertex = (spot as? PointSpot.Vertex)?.index
    meshDeletePressEdge = (spot as? PointSpot.Edge)?.edge
    targetAtPress = t; original = model; dragging = true
}

internal fun CanvasEditor.releaseMeshDelete(viewport: CanvasViewport) {
    val t = targetAtPress ?: target()
    if (meshErasing) {
        meshErasing = false; dragging = false
        val verts = meshEraserVertices
        val edges = meshEraserEdges
        meshEraserVertices = emptySet(); meshEraserEdges = emptySet()
        targetAtPress = null; original = null
        if (t == null || !editable) return
        if (verts.isNotEmpty()) topology("delete", picked = verts)
        else if (edges.isNotEmpty()) topology("release_edges", picked = emptySet(), edges = edges)
        return
    }
    if (meshDeleteClickPending) {
        meshDeleteClickPending = false; dragging = false
        val v = meshDeletePressVertex
        val e = meshDeletePressEdge
        val pressPos = meshDeletePressPos
        val movedTooFar = (cursor?.let { (it - pressPos).getDistance() > 3f } ?: false)
        meshDeletePressVertex = null; meshDeletePressEdge = null
        targetAtPress = null; original = null
        if (movedTooFar || t == null || t.kind != "mesh" || !editable) return
        val twin = if (pointMirror) pointSpot(mirrored(pressPos, t, viewport), t, viewport) else null
        when {
            v != null -> {
                val removed = setOf(v) + setOfNotNull((twin as? PointSpot.Vertex)?.index)
                topology("delete", picked = removed)
            }
            e != null -> {
                val released = setOf(e) + setOfNotNull((twin as? PointSpot.Edge)?.edge)
                topology("release_edges", picked = emptySet(), edges = released)
            }
        }
    }
}

/** Deletes what the selection holds in Edit mode: the selected edges in edge mode, otherwise the selected vertices. */
internal fun CanvasEditor.deleteMeshSelectionImpl() {
    if (elementMode == 1 && selectedEdges.isNotEmpty()) topology("delete_edges", picked = emptySet(), edges = selectedEdges)
    else topology("delete")
}

/** Selects the target mesh's outline vertices, or with [inner] every vertex off the outline. */
internal fun CanvasEditor.selectOutlineImpl(inner: Boolean) {
    val t = target()?.takeIf { it.kind == "mesh" } ?: return
    val outline = MeshManualOps.outlineVertices(t.indices)
    vertices = if (inner) (0 until t.geometry.base.size / 2).filterTo(LinkedHashSet()) { it !in outline } else outline
    selectedEdges = emptySet(); selectedFaces = emptySet()
}

/** Commits the knife polyline. All or nothing - see [MeshRefinementOps.knifeCut]. */
internal fun CanvasEditor.finishKnifeImpl() {
    val t = target() ?: return
    val input = knifeInput ?: return
    if (!editable || t.kind != "mesh" || t.id != knifeDrawableId || input.targetId != t.id || input.inputs.size < 2) return
    val anchors = input.inputs
    // The anchors were resolved against the mesh the first click saw, so the cut is built on that one too.
    val mesh = input.model.rig.puppet.drawables.firstOrNull { it.id.raw == t.id }?.mesh
    val outcome = mesh?.let { runCatching { CanvasTopology.build(it, "knife", emptySet(), anchors) }.getOrNull() }
    if (outcome == null) {
        error = tr("editor.knifeCannotConnect")
        return
    }
    commitInput(input, listOf(buildJsonObject {
        put("op", "canvas_topology"); put("id", t.id); put("action", "knife")
        put("vertices", JsonArray(emptyList()))
        put("anchors", CanvasTopology.encodeAnchors(anchors))
    })) {
        if (knifeInput === input) knifeInput = null
        knifeDraft = emptyList()
        vertices = CanvasTopology.selectedVertices(outcome)
        selectedEdges = emptySet(); selectedFaces = emptySet()
        topologyFills = null
    }
}

/**
 * Resolve both hover and press through the same screen-space snap, then store mesh-space anchors.
 *
 * Snapping is not optional: a vertex within [knifeSnapRadius] wins, then an edge, and anything further
 * away lands as a new free point. Edges take the point on them under the pointer - never their midpoint.
 * [bypass] is the Shift escape hatch, for the free point that has to sit on top of a vertex.
 */
internal fun CanvasEditor.knifeAnchor(pos: Offset, t: CanvasTarget, viewport: CanvasViewport, bypass: Boolean = false) : MeshRefinementOps.KnifeAnchor =
    when (val spot = resolveMeshSpot(pos, t, viewport, updateHover = true, bypassSnap = bypass)) {
        is PointSpot.Vertex -> MeshRefinementOps.KnifeAnchor.AtVertex(spot.index)
        is PointSpot.Edge -> spot.rest
        is PointSpot.Free -> spot.rest
    }

internal fun CanvasEditor.knifeAnchorScreenImpl(anchor: MeshRefinementOps.KnifeAnchor, t: CanvasTarget, viewport: CanvasViewport) : Offset? =
    when (anchor) {
        is MeshRefinementOps.KnifeAnchor.AtVertex -> screen(t.geometry.points, t, viewport).getOrNull(anchor.index)
        is MeshRefinementOps.KnifeAnchor.AtPoint -> {
            val posed = runCatching {
                DeformPathTools.bind(t.geometry.base, t.indices, anchor.x, anchor.y).position(t.geometry.points)
            }.getOrElse { anchor.x to anchor.y }
            screen(floatArrayOf(posed.first, posed.second), t, viewport).firstOrNull()
        }
    }

/** The target's vertices inside the brush radius, in screen space. */
internal fun CanvasEditor.edgesWithin(start: Offset, end: Offset, t: CanvasTarget, viewport: CanvasViewport) : Set<MeshElement.Edge> {
    val r = (radius * viewport.scale).toFloat()
    val points = screen(t.geometry.points, t, viewport)
    return MeshTopology.uniqueEdges(t.indices).filterTo(LinkedHashSet()) { edge ->
        CanvasGestureGeometry.segmentDistance(start, end, points[edge.endpointLow], points[edge.endpointHigh]) <= r
    }
}

internal fun CanvasEditor.selectAllImpl(invert: Boolean) {
    // Paint selects pixels: Ctrl+A takes the whole layer, Ctrl+I turns the selection inside out.
    if (hierarchyMode == EditHierarchyMode.PAINT) {
        if (invert) invertPaintSelection() else selectAllPaint()
        return
    }
    if (objectMode) {
        objects = state.effectiveVisibleLayerIds.filter { (!invert || it !in objects) && target(model, it, null) != null }.toSet()
        selectLayer(objects.lastOrNull())
    } else if (editsMeshes()) {
        val all = editMeshTargets().associate { t ->
            t.id to (0 until t.count).filterTo(LinkedHashSet()) { !invert || it !in selection[t.id].orEmpty() }
        }
        selection = weldGroups().expand(all).filterValues { it.isNotEmpty() }
    } else target()?.let { t ->
        if (pointElementModes() && t.kind == "mesh" && elementMode == 1) {
            selectedEdges = MeshTopology.uniqueEdges(t.indices).filterTo(LinkedHashSet()) { !invert || it !in selectedEdges }
            vertices = selectedEdges.flatMapTo(LinkedHashSet()) { listOf(it.endpointLow, it.endpointHigh) }
        } else if (pointElementModes() && t.kind == "mesh" && elementMode == 2) {
            selectedFaces = (0 until t.indices.size / 3).filterTo(LinkedHashSet()) { !invert || it !in selectedFaces }
            vertices = selectedFaces.flatMapTo(LinkedHashSet()) { MeshTopology.verticesOfTriangle(t.indices, it) }
        } else {
            vertices = (0 until t.count).filter { !invert || it !in vertices }.toSet()
        }
    }
}

internal fun CanvasEditor.selectLinkedImpl() {
    if (editsMeshes()) {
        // Linked reaches across glue: a glued point joins the pieces of both meshes it sits on.
        val targets = editMeshTargets().associateBy { it.id }
        val adjacency = targets.mapValues { (_, t) -> MeshTopology.buildVertexAdjacency(t.count, t.indices) }
        var current = weldGroups().expand(selection)
        while (true) {
            val grown = current.mapValues { (id, set) ->
                val links = adjacency[id] ?: return@mapValues set
                set.flatMapTo(LinkedHashSet()) { MeshTopology.connectedVertices(links, it) }
            }
            val next = weldGroups().expand(grown)
            if (next == current) break
            current = next
        }
        selection = current.filterValues { it.isNotEmpty() }
        return
    }
    val t = target() ?: return; if (t.indices.isEmpty()) return
    val adjacency = MeshTopology.buildVertexAdjacency(t.count, t.indices)
    vertices = vertices.flatMap { MeshTopology.connectedVertices(adjacency, it) }.toSet()
}

internal fun CanvasEditor.neighbors(t: CanvasTarget) : List<IntArray> = if (t.kind == "mesh") MeshTopology.buildVertexAdjacency(t.count, t.indices) else {
    val columns = t.geometry.columns!! + 1
    (0 until t.count).map { i -> listOfNotNull(if (i % columns > 0) i - 1 else null, if (i % columns < columns - 1) i + 1 else null, if (i >= columns) i - columns else null, if (i + columns < t.count) i + columns else null).toIntArray() }
}
