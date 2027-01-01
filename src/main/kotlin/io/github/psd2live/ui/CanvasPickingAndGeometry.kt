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

internal fun CanvasEditor.dismissPickMenuImpl() {
    if (pickMenu != null || pickMenuHoveredState != null) {
        pickMenu = null
        pickMenuHovered = null
    }
}

internal fun CanvasEditor.selectPickCandidateImpl(candidate: PickCandidate) {
    deselectSkeleton()
    selection = emptyMap()
    selectedEdges = emptySet()
    selectedFaces = emptySet()
    applyObjectPick(candidate.pick, null)
    dismissPickMenu()
}

/** Deformer worlds, O(1) lookup indices, and targets of one puppet at one pose. */
internal class TargetCache(
    val source: PuppetModel,
    val pose: Map<ParameterId, Float>,
    val worlds: Map<DeformerId, DeformerWorld>,
    val ownLayerIdMap: Map<String, String>,
    reusedDeformersById: Map<String, Deformer>? = null,
) {
    val deformersById: Map<String, Deformer> = reusedDeformersById ?: source.deformers.associateBy { it.id.raw }
    val drawablesByOwnLayerId: Map<String, Drawable> by lazy(LazyThreadSafetyMode.NONE) {
        buildMap(source.drawables.size) {
            for (d in source.drawables) {
                val layer = ownLayerIdMap[d.id.raw] ?: continue
                if (!containsKey(layer)) put(layer, d)
            }
        }
    }
    fun drawableForOwnLayer(layerId: String): Drawable? {
        val drawables = source.drawables
        if (drawables.size <= 64) {
            for (i in drawables.indices) {
                val d = drawables[i]
                if (ownLayerIdMap[d.id.raw] == layerId) return d
            }
            return null
        }
        return drawablesByOwnLayerId[layerId]
    }
    val sanitizedPoseMap: Map<String, Float> by lazy(LazyThreadSafetyMode.NONE) {
        if (pose.isEmpty()) emptyMap()
        else {
            val byId = source.parameters.associateBy { it.id }
            val out = LinkedHashMap<String, Float>(pose.size)
            for ((id, value) in pose) {
                val parameter = byId[id] ?: continue
                val finite = if (value.isFinite()) value else parameter.default
                out[id.raw] = finite.coerceIn(parameter.min, parameter.max)
            }
            out
        }
    }
    val targets = HashMap<String, CanvasTarget>()
}

internal fun CanvasEditor.samePose(a: Map<ParameterId, Float>, b: Map<ParameterId, Float>) : Boolean =
    a === b || a == b

internal fun CanvasEditor.targetCache(source: PuppetModel, ownLayerIdMap: Map<String, String> = state.previewModel?.rig?.ownLayerIdByDrawableId.orEmpty()) : TargetCache {
    val rawPose = viewModel.canvasPose(state)
    targetCaches.firstOrNull {
        it.source === source && it.ownLayerIdMap === ownLayerIdMap && samePose(it.pose, rawPose)
    }?.let { return it }
    // Mesh-only drag previews share the exact `source.deformers` list reference, so reuse deformer world matrices.
    val reusableWorlds = targetCaches.firstOrNull {
        it.source.deformers === source.deformers && samePose(it.pose, rawPose)
    }?.worlds
    val reusableDeformersById = targetCaches.firstOrNull {
        it.source.deformers === source.deformers
    }?.deformersById
    val worlds = reusableWorlds ?: run {
        val defaults = source.parameters.associate { it.id to it.default }
        buildRigDeformerWorlds(source.deformers, { p -> rawPose[p] ?: defaults[p] ?: 0f }, { defaults[it] ?: 0f })
    }
    val made = TargetCache(source, rawPose, worlds, ownLayerIdMap, reusedDeformersById = reusableDeformersById)
    targetCaches.removeAll { it.source === source }
    if (targetCaches.size >= 2) targetCaches.removeFirst()
    targetCaches.addLast(made)
    return made
}

internal fun CanvasEditor.computeSelectionHasExtent(
    activeModel: PuppetModel,
    curObjMode: Boolean,
    curHMode: EditHierarchyMode,
) : Boolean {
    if (curObjMode) {
        val targets = transformTargets(activeModel)
        if (targets.isEmpty()) return false
        // A lone rotation deformer uses its pivot/tip arrow rather than a rectangular box.
        if (targets.size == 1 && targets[0].kind == "rotation") return false
        return true
    }
    if (curHMode != EditHierarchyMode.DEFORM && curHMode != EditHierarchyMode.EDIT) return false
    if (editsMeshes()) {
        var firstX = Float.NaN
        var firstY = Float.NaN
        for (t in weightBindingMeshTargets()) {
            val pts = t.geometry.points
            val sel = selection[t.id] ?: continue
            for (idx in sel) {
                if (idx !in 0 until t.count) continue
                val x = pts[idx * 2]; val y = pts[idx * 2 + 1]
                if (firstX.isNaN()) { firstX = x; firstY = y }
                else if (x != firstX || y != firstY) return true
            }
        }
        return false
    }
    val t = target() ?: return false
    if (t.kind == "rotation") return true
    if (t.kind !in POINT_BOX_KINDS) return false
    val points = t.geometry.points
    var firstX = Float.NaN
    var firstY = Float.NaN
    for (idx in vertices) {
        if (idx !in 0 until t.count) continue
        val x = points[idx * 2]; val y = points[idx * 2 + 1]
        if (firstX.isNaN()) { firstX = x; firstY = y }
        else if (x != firstX || y != firstY) return true
    }
    return false
}

/**
 * The selection's target on the document's puppet, without the gesture in progress: for what shows what is selected
 * (status bar, tool options), which then does not read the preview a drag replaces every frame and recompose with it.
 */
internal fun CanvasEditor.selectionTargetImpl(layerId: String?, deformerId: String?) : CanvasTarget? = target(editSource, layerId, deformerId)

internal fun CanvasEditor.targetImpl(source: PuppetModel?, layerId: String?, deformerId: String?) : CanvasTarget? {
    // Panels can be composed before a project is loaded or while it is closing.
    val resolvedSource = source ?: return null
    val currentState = state
    val rig = currentState.previewModel?.rig ?: return null
    if (deformerId == null && layerId == null) return null
    val cache = targetCache(resolvedSource, rig.ownLayerIdByDrawableId)
    val deformer = if (deformerId != null) cache.deformersById[deformerId] else null
    val drawable = if (deformer == null && layerId != null) cache.drawableForOwnLayer(layerId) else null
    val kind: String; val id: String; val parent: DeformerId?; val indices: IntArray
    val drawableMesh = drawable?.mesh
    if (deformer is Deformer.Warp) {
        if (!deformer.isSelectable || !deformer.isVisible || currentState.deformerVisibility[deformer.id.raw] == false) return null
        kind = "warp"; id = deformer.id.raw; parent = deformer.parent
        indices = IntArray(0)
    } else if (deformer is Deformer.Rotation) {
        if (!deformer.isSelectable || !deformer.isVisible || currentState.deformerVisibility[deformer.id.raw] == false) return null
        kind = "rotation"; id = deformer.id.raw; parent = deformer.parent; indices = IntArray(0)
    } else if (drawable != null && drawableMesh != null) {
        if (layerId !in currentState.effectiveVisibleLayerIds || !drawable.isSelectable) return null
        kind = "mesh"; id = drawable.id.raw; parent = drawable.parentDeformerId; indices = drawableMesh.indices
    } else return null
    val worlds = cache.worlds
    if (parent != null && worlds[parent] == null) return null
    return try {
        cache.targets.getOrPut("$kind:$id") {
            CanvasTarget(
                kind, id,
                RigGeometryTools.geometry(resolvedSource, kind, id, cache.sanitizedPoseMap),
                DrawableSpaceMapping(parent?.let { worlds[it] }),
                indices,
            )
        }
    } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        null
    }
}

internal fun CanvasEditor.screenImpl(local: FloatArray, target: CanvasTarget, viewport: CanvasViewport) : List<Offset> {
    if (target.kind == "rotation" && local.size == 4) {
        val projection = rotationProjection(local[0], local[1], viewport, target.mapping)
        return listOf(projection.toScreen(Offset(local[0], local[1])), projection.toScreen(Offset(local[2], local[3])))
    }
    val world = target.mapping.localToWorld(local)
    return (world.indices step 2).map { Offset(viewport.x(world[it]).toFloat(), viewport.yFromWorld(world[it + 1]).toFloat()) }
}

/** Use the same parent-local endpoints for placement, drawing, hit-testing and dragging. */
internal fun CanvasEditor.rotationGuideScreenImpl(t: CanvasTarget, viewport: CanvasViewport) : List<Offset> {
    if (t.kind != "rotation") return emptyList()
    return screen(t.geometry.points, t, viewport)
}

internal fun CanvasEditor.localImpl(point: Offset, target: CanvasTarget, viewport: CanvasViewport, seed: Pair<Float, Float>) : Pair<Float, Float> {
    if (target.kind == "rotation") {
        val base = target.geometry.points
        val result = rotationProjection(base[0], base[1], viewport, target.mapping).toLocal(point)
        return result.x to result.y
    }
    val world = floatArrayOf(((point.x - viewport.offsetX) / viewport.scale).toFloat(), -((point.y - viewport.offsetY) / viewport.scale).toFloat())
    // Reach-uncapped inverse: the damped worldToLocal clamps steps at 0.5 UV and, when seeded at
    // the cage centre, never reaches a corner — Bezier/placement tips then collapse inward.
    val seedLocal = floatArrayOf(seed.first, seed.second)
    val result = target.mapping.worldToLocalLinearized(world, seedLocal, world, setOf(0))
    return result[0] to result[1]
}

/**
 * The pose, evaluated once per (rig, pose) rather than once per caller.
 *
 * Hit-testing wants the same deformation more than once on a single pointer move, and a full CPU
 * evaluation is far too much to run per caller. Keyed on the puppet the canvas is actually drawing,
 * so a gesture's preview is what gets measured, exactly as the painter measures it.
 */
internal fun CanvasEditor.evaluatedGeometryImpl() : RigDeformedGeometry? {
    val drawn = drawnPreview ?: return null
    val pose = viewModel.canvasPose(state)
    if (cachedGeometrySource !== drawn.rig.puppet || cachedGeometryPose != pose) {
        cachedGeometrySource = drawn.rig.puppet
        cachedGeometryPose = pose
        cachedGeometry = RigCanvasSupport.evaluate(drawn, pose, transient = displayPuppet != null)
    }
    return cachedGeometry
}

/** Layers under [pos], in the order a Ctrl-click cycles them. Empty when nothing is pickable. */
internal fun CanvasEditor.layerCandidatesImpl(pos: Offset, viewport: CanvasViewport) : List<String> {
    val source = state.previewModel ?: return emptyList()
    val geometry = evaluatedGeometry() ?: return emptyList()
    if (cachedBoundsGeometry !== geometry) {
        cachedBounds = RigCanvasSupport.boundsByDrawable(geometry)
        cachedBoundsGeometry = geometry
    }
    val visibleIds = if (state.pinnedAwayReferenceIds.isEmpty()) {
        state.effectiveVisibleLayerIds
    } else {
        state.effectiveVisibleLayerIds - state.pinnedAwayReferenceIds
    }
    return RigCanvasSupport.hitLayers(
        source,
        cachedBounds,
        viewport.canvasX(pos.x.toInt()),
        viewport.canvasY(pos.y.toInt()),
        // Reference layers pinned to another keyform are not on the canvas to pick.
        visibleIds,
        geometry,
        state.drawOrderOverrides
    ).filter { target(source.rig.puppet, it, null) != null }
}

/**
 * The corner mark of each warp the canvas is drawing a guide for, by deformer id, in screen space,
 * in the order they are painted.
 *
 * Read by the pick. The painting does not come through here — [RigInformationOverlay] draws the mark
 * inside the very loop that draws the lattice, off the very points it draws it with, which is what
 * makes the mark part of the deformer instead of a layer sitting on top of it. This is the same
 * geometry, asked for by the same rule and fetched from the same probe, so the two cannot disagree
 * about where a mark is or whether there is one.
 */
internal fun CanvasEditor.deformerCornersImpl(viewport: CanvasViewport) : Map<String, java.awt.geom.Area> {
    val source = drawnPreview?.rig?.puppet ?: return emptyMap()
    val ids = activeWarpIds()
    if (ids.isEmpty()) return emptyMap()
    // The marks are constructive Areas, rebuilt only when the lattices or the camera move, not per hover.
    val points = warpOutlinePoints(source, ids)
    if (cachedCornersPoints !== points || cachedCornersViewport != viewport) {
        cachedCorners = RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(source, points), viewport)
        cachedCornersPoints = points
        cachedCornersViewport = viewport
    }
    return cachedCorners
}

/**
 * The warps the canvas is drawing guides for right now.
 *
 * This rule used to live in the viewport, which was enough while the viewport was the only thing
 * that cared. The corner marks care too, and a mark that outlives the deformer it belongs to is
 * exactly what a second copy of this rule produces — so it lives here, where the painter and the
 * pick both ask it and cannot get different answers.
 *
 * A selected mesh shows none of them, a selected deformer shows itself and everything under it,
 * and with nothing selected the whole rig shows unless the tab asked for the selection only. The
 * channel as a whole stays off unless the tab wants it or a warp is involved, so an untouched rig
 * in a tab without the option stays as clean as it was.
 */
internal fun CanvasEditor.activeWarpIdsImpl(canvasState: PSD2LiveState) : Set<String> {
    if (skeletonSelected) return emptySet()
    val preview = drawnPreview ?: return emptySet()
    val ids = visibleCanvasGuideIds(preview, canvasState, warp = true)
    // Deform and Edit draw the warp in hand on the overlay, as editable points; the guide's copy of it would
    // lie under those in other colours and sizes.
    val held = target()?.takeIf { it.kind == "warp" && (hierarchyMode == EditHierarchyMode.DEFORM || hierarchyMode == EditHierarchyMode.EDIT) }
    return if (held != null) ids - held.id else ids
}

/**
 * The rotations the canvas is drawing global guides for right now.
 * [TabViewOptions.showRotation] owns the channel — hierarchy mode only seeds presets, never forces.
 */
internal fun CanvasEditor.activeRotationIdsImpl(canvasState: PSD2LiveState) : Set<String> {
    if (skeletonSelected) return emptySet()
    val preview = drawnPreview ?: return emptySet()
    return visibleCanvasGuideIds(preview, canvasState, warp = false)
}

/**
 * Each shown warp's lattice in canvas space, fetched through the same probe the lattice channel
 * draws from — so a mark is placed off the very geometry the deformer is drawn with, rather than off
 * a second opinion about it.
 *
 * Cached against the pose and the shown set, because the probe evaluates a deformation per warp and
 * the pointer asks on every move.
 */
internal fun CanvasEditor.warpOutlinePoints(source: PuppetModel, ids: Set<String>) : Map<String, FloatArray> {
    val shownPose = viewModel.canvasPose(state)
    if (warpOutlineSource !== source || warpOutlinePose != shownPose || warpOutlineIds != ids) {
        warpOutlineSource = source
        warpOutlinePose = shownPose
        warpOutlineIds = ids
        warpOutlinePoints = RigInformationOverlay.warpPoints(source, shownPose, ids)
    }
    return warpOutlinePoints
}

/**
 * The deformer whose corner mark is under [pos], or null when the pointer is between them.
 *
 * No ordering to it: each mark is only the band of it that is not covered by a smaller one, so the
 * bands do not overlap and whichever contains the pointer is the one the artist is pointing at —
 * which is the same thing as the one they can see.
 */
internal fun CanvasEditor.badgeAt(pos: Offset, viewport: CanvasViewport) : String? =
    deformerCorners(viewport).entries.firstOrNull { it.value.contains(pos.x.toDouble(), pos.y.toDouble()) }?.key

/**
 * Visible warp deformers that can be directly picked on canvas when `showWarp` is ON,
 * including when nothing is currently selected.
 */
internal fun CanvasEditor.pickableVisibleWarpIds() : Set<String> {
    if (skeletonSelected || !state.showWarp) return emptySet()
    val active = activeWarpIds()
    if (active.isNotEmpty()) return active
    if (state.selectedLayerId == null && state.selectedDeformerId == null && objects.isEmpty()) {
        val source = drawnPreview?.rig?.puppet ?: return emptySet()
        val vis = state.deformerVisibility
        if (cachedPickableWarpsSource === source && cachedPickableWarpsVisibility === vis) {
            return cachedPickableWarps
        }
        val result = source.deformers
            .filterIsInstance<Deformer.Warp>()
            .map { it.id.raw }
            .filterTo(LinkedHashSet()) { state.isDeformerVisible(it) && target(source, null, it) != null }
        cachedPickableWarpsSource = source
        cachedPickableWarpsVisibility = vis
        cachedPickableWarps = result
        return result
    }
    return emptySet()
}

/**
 * Visible rotation deformers that can be directly picked on canvas when `showRotation` is ON,
 * including when nothing is currently selected.
 */
internal fun CanvasEditor.pickableVisibleRotationIds() : Set<String> {
    if (skeletonSelected || !state.showRotation) return emptySet()
    val active = activeRotationIds()
    if (active.isNotEmpty()) return active
    if (state.selectedLayerId == null && state.selectedDeformerId == null && objects.isEmpty()) {
        val source = drawnPreview?.rig?.puppet ?: return emptySet()
        val vis = state.deformerVisibility
        if (cachedPickableRotationsSource === source && cachedPickableRotationsVisibility === vis) {
            return cachedPickableRotations
        }
        val result = source.deformers
            .filterIsInstance<Deformer.Rotation>()
            .map { it.id.raw }
            .filterTo(LinkedHashSet()) { state.isDeformerVisible(it) && target(source, null, it) != null }
        cachedPickableRotationsSource = source
        cachedPickableRotationsVisibility = vis
        cachedPickableRotations = result
        return result
    }
    return emptySet()
}

/**
 * Direct hit-test against visible deformer badges, rotation pivots/arms, and warp outlines.
 * Works even when nothing is currently selected as long as deformer guides are visible.
 */
internal fun CanvasEditor.deformerHitAt(pos: Offset, viewport: CanvasViewport) : String? {
    badgeAt(pos, viewport)?.let { return it }
    val source = drawnPreview?.rig?.puppet ?: return null
    val warpIds = pickableVisibleWarpIds()
    if (warpIds.isNotEmpty()) {
        val points = warpOutlinePoints(source, warpIds)
        val corners = if (cachedCornersPoints === points && cachedCornersViewport == viewport) {
            cachedCorners
        } else if (cachedPickableCornersPoints === points && cachedPickableCornersViewport == viewport) {
            cachedPickableCorners
        } else {
            RigCanvasSupport.deformerCorners(RigCanvasSupport.deformerOutlines(source, points), viewport).also {
                cachedPickableCorners = it
                cachedPickableCornersPoints = points
                cachedPickableCornersViewport = viewport
            }
        }
        corners.entries.firstOrNull { it.value.contains(pos.x.toDouble(), pos.y.toDouble()) }?.key?.let { return it }

        var bestWarpId: String? = null
        var bestArea = Float.MAX_VALUE
        for (warp in source.deformers.filterIsInstance<Deformer.Warp>()) {
            val id = warp.id.raw
            if (id !in warpIds) continue
            val pts = points[id] ?: continue
            val cols = warp.columns + 1
            val rows = warp.rows + 1
            if (pts.size < rows * cols * 2) continue
            fun screenPt(r: Int, c: Int): Offset {
                val idx = (r * cols + c) * 2
                return Offset(viewport.x(pts[idx]).toFloat(), viewport.yFromWorld(pts[idx + 1]).toFloat())
            }
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            var hitOutline = false
            // Check perimeter segments (top, bottom, left, right edges of the warp lattice).
            for (c in 0 until cols - 1) {
                val t0 = screenPt(0, c); val t1 = screenPt(0, c + 1)
                val b0 = screenPt(rows - 1, c); val b1 = screenPt(rows - 1, c + 1)
                if (distanceToSegment(pos, t0, t1) <= 8f || distanceToSegment(pos, b0, b1) <= 8f) hitOutline = true
            }
            for (r in 0 until rows - 1) {
                val l0 = screenPt(r, 0); val l1 = screenPt(r + 1, 0)
                val r0 = screenPt(r, cols - 1); val r1 = screenPt(r + 1, cols - 1)
                if (distanceToSegment(pos, l0, l1) <= 8f || distanceToSegment(pos, r0, r1) <= 8f) hitOutline = true
            }
            if (hitOutline) {
                for (i in 0 until rows * cols) {
                    val sx = viewport.x(pts[i * 2]).toFloat()
                    val sy = viewport.yFromWorld(pts[i * 2 + 1]).toFloat()
                    if (sx < minX) minX = sx; if (sx > maxX) maxX = sx
                    if (sy < minY) minY = sy; if (sy > maxY) maxY = sy
                }
                val area = (maxX - minX) * (maxY - minY)
                if (area < bestArea) {
                    bestArea = area
                    bestWarpId = id
                }
            }
        }
        if (bestWarpId != null) return bestWarpId
    }
    val rotationIds = pickableVisibleRotationIds()
    if (rotationIds.isNotEmpty()) {
        val shownPose = viewModel.canvasPose(state)
        val needles = if (
            cachedHitNeedlesSource === source &&
            cachedHitNeedlesPose == shownPose &&
            cachedHitNeedlesViewport == viewport &&
            cachedHitNeedlesIds == rotationIds
        ) {
            cachedHitNeedles
        } else {
            RigInformationOverlay.rotationNeedles(
                source, shownPose, viewport, rotationIds,
                state.selectedDeformerId, null, dimUnselected = false,
            ).also {
                cachedHitNeedlesSource = source
                cachedHitNeedlesPose = shownPose
                cachedHitNeedlesViewport = viewport
                cachedHitNeedlesIds = rotationIds
                cachedHitNeedles = it
            }
        }
        for (needle in needles) {
            val pivot = Offset(needle.pivot.x, needle.pivot.y)
            val tip = Offset(needle.tip.x, needle.tip.y)
            if ((pos - pivot).getDistance() <= 11f || distanceToSegment(pos, pivot, tip) <= 8f) {
                return needle.rotation.id.raw
            }
        }
    }
    return null
}

/**
 * The layer a click at [pos] picks. Clicking a stack walks it one layer per click — the same rule
 * [RigCanvasSupport.hitLayer] applies in the preview tab — so the layer under the pointer can be
 * reached without naming it in the hierarchy first. Null when nothing pickable is there.
 */
internal fun CanvasEditor.pickLayer(pos: Offset, viewport: CanvasViewport) : String? =
    RigCanvasSupport.nextLayer(layerCandidates(pos, viewport), state.selectedLayerId)

/**
 * Every node a Ctrl-click cycles at [pos], in click order: each layer under the cursor followed by
 * the deformers above it, innermost first, then on to the next layer in the stack.
 *
 * An ancestor is visited once however many layers sit under it, so two braids sharing a head
 * rotation step through that rotation together instead of meeting it twice. Deformers that are
 * hidden, locked or missing from the rig are left out — [target] is the single definition of
 * "pickable" and asking it is what keeps the ring from offering a step that selects nothing.
 */
internal fun CanvasEditor.hierarchyRing(pos: Offset, viewport: CanvasViewport) : List<HierarchyPick> {
    val preview = state.previewModel ?: return emptyList()
    val source = preview.rig.puppet
    val ring = mutableListOf<HierarchyPick>()
    val seen = mutableSetOf<String>()
    layerCandidates(pos, viewport).forEach { layerId ->
        val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == layerId }
        if (drawable != null && seen.add("mesh:$layerId")) ring += HierarchyPick(layerId = layerId)
        var parent = drawable?.parentDeformerId
        while (parent != null) {
            val id = parent.raw

            if (!seen.add("deformer:$id")) break
            val deformer = source.deformers.firstOrNull { it.id == parent } ?: break
            if (target(source, null, id) == null) break
            ring += HierarchyPick(deformerId = id)
            parent = deformer.parent
        }
    }
    return ring
}

/**
 * What a click at [pos] picks.
 *
 * Plain click (`ctrl = false`) is deterministic and always picks the topmost hit (corner badge
 * or topmost ArtMesh in draw order) — never accidentally cycling/penetrating behind it.
 * `Ctrl+Click` penetrates TransformBox/parents directly to ArtMeshes and steps through overlapping
 * candidates.
 */
internal fun CanvasEditor.objectPick(pos: Offset, viewport: CanvasViewport, ctrl: Boolean) : HierarchyPick? {
    if (!ctrl) {
        deformerHitAt(pos, viewport)?.let { return HierarchyPick(deformerId = it) }
        val topLayer = layerCandidates(pos, viewport).firstOrNull()
        return topLayer?.let { HierarchyPick(layerId = it) }
    }
    val ring = hierarchyRing(pos, viewport)
    if (ring.isEmpty()) {
        deformerHitAt(pos, viewport)?.let { return HierarchyPick(deformerId = it) }
        return null
    }
    val layers = ring.mapNotNull { it.layerId }
    if (layers.isNotEmpty()) {
        val current = if (state.selectedDeformerId == null) layers.indexOf(state.selectedLayerId) else -1
        val nextLayer = if (current < 0) layers.first() else layers[(current + 1) % layers.size]
        return HierarchyPick(layerId = nextLayer)
    }
    val current = ring.indexOfFirst { it.deformerId != null && it.deformerId == state.selectedDeformerId }
    return if (current < 0) ring.first() else ring[(current + 1) % ring.size]
}

/**
 * Overlapping ArtMeshes & their parent Warps/Rotations under [pos] in draw order,
 * used by the Alt+Click floating Pick Menu.
 */
internal fun CanvasEditor.pickCandidatesAt(pos: Offset, viewport: CanvasViewport) : List<PickCandidate> {
    val preview = state.previewModel ?: return emptyList()
    val source = preview.rig.puppet
    val out = mutableListOf<PickCandidate>()
    val seen = mutableSetOf<String>()

    deformerHitAt(pos, viewport)?.let { id ->
        val deformer = source.deformers.firstOrNull { it.id.raw == id }
        if (deformer != null && target(source, null, id) != null && seen.add("deformer:$id")) {
            out += PickCandidate(
                pick = HierarchyPick(deformerId = id),
                id = id,
                name = deformer.name.ifBlank { id },
                kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP,
                depth = 0,
            )
        }
    }

    layerCandidates(pos, viewport).forEach { layerId ->
        val drawable = source.drawables.firstOrNull { preview.rig.ownLayerIdByDrawableId[it.id.raw] == layerId }
        if (drawable != null && seen.add("mesh:$layerId")) {
            out += PickCandidate(
                pick = HierarchyPick(layerId = layerId),
                id = layerId,
                name = drawable.name.ifBlank { layerId },
                kind = PickCandidateKind.MESH,
                depth = 0,
            )
        }
        var parent = drawable?.parentDeformerId
        var depth = 1
        while (parent != null) {
            val id = parent.raw
            if (!seen.add("deformer:$id")) break
            val deformer = source.deformers.firstOrNull { it.id == parent } ?: break
            if (target(source, null, id) == null) break
            out += PickCandidate(
                pick = HierarchyPick(deformerId = id),
                id = id,
                name = deformer.name.ifBlank { id },
                kind = if (deformer is Deformer.Rotation) PickCandidateKind.ROTATION else PickCandidateKind.WARP,
                depth = depth,
            )
            parent = deformer.parent
            depth++
        }
    }
    return out
}

/** Opens the floating Alt+Click Pick Menu if any overlapping ArtMesh/deformer is under [pos]. */
internal fun CanvasEditor.openPickMenuAt(pos: Offset, viewport: CanvasViewport) : Boolean {
    val candidates = pickCandidatesAt(pos, viewport)
    if (candidates.isEmpty()) {
        dismissPickMenu()
        return false
    }
    pickMenu = PickMenuState(screenPos = pos, candidates = candidates)
    pickMenuHovered = null
    return true
}

/**
 * Ctrl+Click penetration: bypasses TransformBox and parent deformers directly to ArtMeshes under [pos],
 * stepping through overlapping candidates on repeated Ctrl+Clicks at the same spot and emitting
 * transient pill feedback (e.g. `2/4: FrontHair`).
 */
internal fun CanvasEditor.ctrlPenetratePick(pos: Offset, viewport: CanvasViewport, nowMs: Long = System.currentTimeMillis()) : Boolean {
    val layers = layerCandidates(pos, viewport)
    if (layers.isEmpty()) {
        lastCtrlPickPos = null
        lastCtrlPickIndex = -1
        lastCtrlPickCandidates = emptyList()
        return false
    }
    val sameSpot = lastCtrlPickPos != null &&
        (pos - lastCtrlPickPos!!).getDistance() <= 10f &&
        lastCtrlPickCandidates == layers
    val nextIndex = if (sameSpot) {
        (lastCtrlPickIndex + 1) % layers.size
    } else if (state.selectedDeformerId == null && state.selectedLayerId == layers[0] && layers.size > 1) {
        1
    } else {
        0
    }
    lastCtrlPickPos = pos
    lastCtrlPickIndex = nextIndex
    lastCtrlPickCandidates = layers

    val chosenLayerId = layers[nextIndex]
    deselectSkeleton()
    selection = emptyMap()
    selectedEdges = emptySet()
    selectedFaces = emptySet()
    objects = setOf(chosenLayerId)
    if (state.selectedLayerId != chosenLayerId || state.selectedDeformerId != null) {
        selectLayer(chosenLayerId)
    }
    val displayName = displayNameForPick(HierarchyPick(layerId = chosenLayerId)) ?: chosenLayerId
    showTransientFeedback("${nextIndex + 1}/${layers.size}: $displayName", screenPos = pos, nowMs = nowMs)
    return true
}

/**
 * Selects [pick]; [add] is true for Shift (toggle add/remove), false for Alt (remove), null to replace.
 *
 * Picking a deformer drops the layer set: the two are different kinds of target, and holding both
 * would leave the canvas framing one while the hierarchy panel listed the other.
 */
internal fun CanvasEditor.applyObjectPick(pick: HierarchyPick, add: Boolean?) {
    val layer = pick.layerId
    if (layer == null) {
        val deformerId = pick.deformerId
        if ((add == true || add == false) && state.selectedDeformerId == deformerId) {
            selectDeformer(null)
        } else {
            objects = emptySet()
            if (state.selectedDeformerId != deformerId) selectDeformer(deformerId)
        }
        return
    }
    val next = when (add) {
        true -> if (layer in objects) objects - layer else objects + layer
        false -> objects - layer
        null -> if (layer in objects && objects.size == 1) objects else setOf(layer)
    }
    objects = next
    if (next.isEmpty()) {
        selectLayer(null)
    } else if (add == true && layer in next) {
        selectLayer(layer)
    } else if (state.selectedLayerId !in next || state.selectedDeformerId != null) {
        selectLayer(next.lastOrNull())
    }
}
