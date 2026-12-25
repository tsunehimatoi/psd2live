package io.github.psd2live.core

import io.github.psd2live.document.*
import kotlinx.serialization.json.*
import io.github.psd2live.rig.edit.MergeTarget
import io.github.psd2live.rig.edit.MeshRefinementOps
import io.github.psd2live.rig.edit.MeshElement
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.edit.MeshTopologyEdit
import io.github.psd2live.rig.edit.MeshTopologyOps
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.edit.withDeformerPart
import io.github.psd2live.rig.edit.withMeshTopologyEdit
import io.github.psd2live.rig.eval.warpApply
import io.github.psd2live.rig.eval.warpInverseToleranceSquared
import io.github.psd2live.rig.eval.warpRemapPoint
import io.github.psd2live.rig.eval.warpRemapPoints
import io.github.psd2live.rig.model.*
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.PI

/**
 * A copy of this mesh with every vertex shifted by [shift], and each vertex's UV shifted by the same
 * amount in UV space.
 *
 * This is what keeps editing from changing the picture: a vertex carries the texel it samples along with
 * it, so the triangle keeps covering the same image wherever the vertex is dragged to. The UV side of the
 * shift comes from [RigGeometryTools.uvAffine], the drawable's own position-to-UV map, which every
 * generated mesh satisfies exactly - so the render is not merely close to the original, it is the same
 * mapping evaluated at moved points.
 *
 * A mesh that cannot pin an affine down (degenerate, or hand-built by something else) falls back to
 * leaving the UVs alone, which is the old behaviour rather than a wrong guess.
 */
internal fun DrawableMesh.movedBy(shift: FloatArray): DrawableMesh {
    require(shift.size == positions.size) { "A vertex shift must match the mesh" }
    val moved = FloatArray(positions.size) { positions[it] + shift[it] }
    val phi = RigGeometryTools.uvAffine(positions, uvs) ?: return DrawableMesh(moved, uvs, indices)
    val movedUvs = FloatArray(uvs.size)
    for (i in moved.indices step 2) {
        movedUvs[i] = phi[0] * moved[i] + phi[1] * moved[i + 1] + phi[4]
        movedUvs[i + 1] = phi[2] * moved[i] + phi[3] * moved[i + 1] + phi[5]
    }
    return DrawableMesh(moved, movedUvs, indices)
}

/** Replayable canvas operations. The preview and persisted history use this same reducer. */
/**
 * Greedy nearest-neighbor weld: each vertex of mesh A takes at most one unused vertex of mesh B
 * inside [distance]. Both buffers are interleaved x,y positions in the same space.
 */
internal fun matchGluePairs(positionsA: FloatArray, positionsB: FloatArray, distance: Float): List<GluePair> {
    val usedB = mutableSetOf<Int>()
    return (0 until positionsA.size / 2).mapNotNull { i ->
        var nearest = -1
        var best = distance
        for (j in 0 until positionsB.size / 2) {
            if (j in usedB) continue
            val d = kotlin.math.hypot(
                positionsA[i * 2] - positionsB[j * 2],
                positionsA[i * 2 + 1] - positionsB[j * 2 + 1],
            )
            if (d <= best) {
                nearest = j
                best = d
            }
        }
        if (nearest < 0) null else {
            usedB += nearest
            GluePair(i, nearest, 0.5f, 0.5f)
        }
    }
}

/** Visible-order range from [anchor] through [clicked], or just [clicked] when the anchor is not in the list. */
internal fun layerSelectionRange(orderedLayerIds: List<String>, anchor: String?, clicked: String): List<String> {
    val from = orderedLayerIds.indexOf(anchor)
    val to = orderedLayerIds.indexOf(clicked)
    if (from < 0 || to < 0) return listOf(clicked)
    val start = minOf(from, to)
    val end = maxOf(from, to)
    return orderedLayerIds.subList(start, end + 1)
}

internal object CanvasEdits {
    /**
     * Attaches normalized rest-space vertex anchors (`rest_positions`) onto an unbaselined ArtMesh
     * `canvas_geometry` command so future remeshes can resample its deltas cleanly.
     */
    fun withRestAnchors(model: PuppetModel, edit: JsonObject): JsonObject {
        if (edit["op"]?.jsonPrimitive?.contentOrNull != "canvas_geometry") return edit
        if (edit["mesh_baseline"] != null || MeshSpatialResampler.REST_POSITIONS_KEY in edit) return edit
        val kind = edit["kind"]?.jsonPrimitive?.contentOrNull ?: return edit
        if (kind in setOf("warp", "rotation")) return edit
        val id = edit["id"]?.jsonPrimitive?.contentOrNull ?: return edit
        val mesh = model.findDrawable(id)?.mesh ?: return edit
        return MeshSpatialResampler.attachRestPositions(edit, mesh.positions)
    }

    fun applyGeometryDirect(
        model: PuppetModel,
        kind: String,
        id: String,
        key: Map<String, Float>,
        explicitPose: Map<String, Float>? = null,
        points: FloatArray,
        keepScale: Boolean = false,
        preserveImage: Boolean? = null,
        preserveChildren: Boolean = false,
    ): PuppetModel = applyGeometryInternal(
        model = model,
        kind = kind,
        id = id,
        key = key,
        explicitPose = explicitPose,
        keepScale = keepScale,
        preserveImage = preserveImage,
        preserveChildren = preserveChildren,
        pointsResolver = { points },
    )

    private fun applyGeometryInternal(
        model: PuppetModel,
        kind: String,
        id: String,
        key: Map<String, Float>,
        explicitPose: Map<String, Float>?,
        keepScale: Boolean,
        preserveImage: Boolean?,
        preserveChildren: Boolean,
        pointsResolver: (FloatArray) -> FloatArray,
    ): PuppetModel {
        val pose = explicitPose ?: key
        val geometry = RigGeometryTools.geometry(model, kind, id, if (pose.isEmpty()) key else pose)
        val points = pointsResolver(geometry.points)
        require(points.isNotEmpty() && points.size % 2 == 0 && points.all(Float::isFinite))
        val blendEdit = model.parameters.any { parameter ->
            parameter.kind == io.github.psd2live.document.ParameterKind.BLEND_SHAPE &&
                abs((key[parameter.id.raw] ?: 0f)) >= io.github.psd2live.rig.model.EPS_KEY
        }
        require(points.size == geometry.points.size)
        if (key.isNotEmpty()) require(geometry.axes.all { it.parameterId.raw in key }) { "Include every bound parameter axis" }
        return if (kind == "rotation") {
            val rotation = model.deformers.single { it.id.raw == id } as Deformer.Rotation
            require(points.size == 4)
            val length = RigGeometryTools.rotationHandleLength(model, rotation)
            val dx = points[2] - points[0]; val dy = points[3] - points[1]
            val prevLen = kotlin.math.hypot(
                geometry.points[2] - geometry.points[0],
                geometry.points[3] - geometry.points[1],
            )
            val prevScale = (prevLen / length).coerceAtLeast(1e-5f)
            val scale = if (keepScale) prevScale
            else (kotlin.math.hypot(dx, dy) / length).coerceAtLeast(1e-5f)
            require(scale > 1e-5f) { "Rotation scale must be positive" }
            val wrapped = kotlin.math.atan2(dy, dx) * 180f / kotlin.math.PI.toFloat() - rotation.baseAngle
            val reference = geometry.rotationAngle ?: 0f
            val angle = wrapped + 360f * kotlin.math.round((reference - wrapped) / 360f)
            val blend = if (blendEdit) null else RigGeometryTools.rotationBlendOffset(model, id, pose)
            val form = RotationPivotForm(
                points[0] - (blend?.originX ?: 0f),
                points[1] - (blend?.originY ?: 0f),
                angle - (blend?.angle ?: 0f),
                scale - (blend?.scale ?: 0f),
            )
            if (key.isEmpty()) model.copy(deformers = model.deformers.map { if (it.id == rotation.id) rotation.copy(geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), form)))) else it })
            else applyKeyformSet(model, RigKeyformSetEdit(RigTargetRef(RigTargetKind.ROTATION_DEFORMER, id), key, RigKeyformGeometryEdit(originX = form.originX, originY = form.originY, angle = form.angle, scale = form.scale)))
        } else if (kind == "warp") {
            val oldWarp = model.deformers.firstOrNull { it.id.raw == id } as? Deformer.Warp
            val oldPoints = geometry.points
            val warpPoints = if (blendEdit) points else {
                val offset = RigGeometryTools.blendOffset(model, "warp", id, pose)
                FloatArray(points.size) { index -> points[index] - offset.getOrElse(index) { 0f } }
            }
            val updated = if (key.isNotEmpty()) {
                applyKeyformSet(model, RigKeyformSetEdit(RigTargetRef(RigTargetKind.WARP_DEFORMER, id), key, RigKeyformGeometryEdit(controlPoints = warpPoints.toList())), capturePose = pose)
            } else {
                val grid = oldWarp?.geometryGrid
                val shift = FloatArray(points.size) { points[it] - oldPoints[it] }
                val newGrid = if (grid != null) {
                    KeyformGrid(grid.axes, grid.cells.map { cell ->
                        val cp = cell.form.controlPoints
                        KeyformCell(cell.coordinate, WarpLatticeForm(FloatArray(cp.size) { j -> cp[j] + shift[j] }))
                    })
                } else {
                    KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(warpPoints))))
                }
                model.copy(deformers = model.deformers.map {
                    if (it.id.raw == id && it is Deformer.Warp) it.copy(geometryGrid = newGrid,
                        blendShapes = it.blendShapes.map { binding -> binding.copy(forms = binding.forms.map { form ->
                            form?.let { value -> WarpForm(FloatArray(value.controlPoints.size) { j -> value.controlPoints[j] + shift[j] },
                                value.opacity, value.multiplyColor, value.screenColor) }
                        }) }) else it
                })
            }
            val shouldPreserveChildren = preserveChildren || (preserveImage == true)
            if (oldWarp != null && shouldPreserveChildren) {
                preserveWarpChildren(updated, oldWarp, oldPoints, points, key)
            } else {
                updated
            }
        } else if (key.isNotEmpty()) {
            val offset = if (blendEdit) FloatArray(0) else RigGeometryTools.blendOffset(model, "mesh", id, pose)
            applyKeyformSet(model, RigKeyformSetEdit(RigTargetRef(RigTargetKind.fromString(kind), id), key,
                RigKeyformGeometryEdit(positionDeltas = points.indices.map { points[it] - geometry.base[it] - offset.getOrElse(it) { 0f } })), capturePose = pose)
        } else {
            val meshPose = explicitPose.orEmpty()
            val displayed = if (meshPose == pose) geometry.points else RigGeometryTools.geometry(model, "mesh", id, meshPose).points
            val shift = FloatArray(points.size) { points[it] - displayed[it] }
            model.copy(drawables = model.drawables.map {
                if (it.id.raw != id) it else it.mesh?.let { mesh ->
                    val keepImg = preserveImage ?: true
                    val moved = if (keepImg) mesh.movedBy(shift) else DrawableMesh(
                        FloatArray(mesh.positions.size) { j -> mesh.positions[j] + shift[j] },
                        mesh.uvs, mesh.indices,
                    )
                    it.copy(mesh = moved, geometryGrid = it.geometryGrid)
                } ?: it
            })
        }
    }

    fun apply(model: PuppetModel, edit: JsonObject): PuppetModel {
        val id = edit.getValue("id").jsonPrimitive.content
        edit["mesh_baseline"]?.let { baseline ->
            val target = model.drawables.singleOrNull { it.id.raw == id }
            require(target?.mesh?.let(RasterMeshJournal::fingerprint) == baseline.jsonPrimitive.content &&
                target?.parentDeformerId?.raw == edit.getValue("mesh_parent").jsonPrimitive.contentOrNull) {
                "The source topology or parent of $id changed since its mesh point edit"
            }
        }
        return when (edit.getValue("op").jsonPrimitive.content) {
            "canvas_create_rotation" -> {
                require(model.deformers.none { it.id.raw == id })
                val addTo = edit["add_to"]?.jsonPrimitive?.contentOrNull ?: "parent_of_selected"
                val origin = edit["origin"]?.jsonArray
                val originX = origin?.get(0)?.jsonPrimitive?.float ?: 0f
                val originY = origin?.get(1)?.jsonPrimitive?.float ?: 0f
                val baseAngle = edit["angle"]?.jsonPrimitive?.float ?: 0f
                val handleLength = edit["handle_length"]?.jsonPrimitive?.float
                require(handleLength == null || (handleLength.isFinite() && handleLength > 1e-6f))
                require(listOf(originX, originY, baseAngle).all(Float::isFinite))

                when (addTo) {
                    "parent_of_deformer" -> {
                        val childId = edit.getValue("deformer_id").jsonPrimitive.content.let(::DeformerId)
                        val child = model.deformers.singleOrNull { it.id == childId }
                            ?: error("Deformer not found: ${childId.raw}")
                        val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId) ?: child.partId
                        require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }
                        val rotation = Deformer.Rotation(
                            DeformerId(id),
                            edit.getValue("name").jsonPrimitive.content,
                            child.parent,
                            partId,
                            baseAngle,
                            KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(originX, originY, 0f, 1f)))),
                            handleLength = handleLength,
                        )
                        if (edit["preservePose"]?.jsonPrimitive?.booleanOrNull == true) {
                            RotationCreationSpace(originX, originY, baseAngle)
                                .wrap(model, rotation, remountDeformers = setOf(childId), remountMeshes = emptySet())
                        } else {
                            model.copy(
                                deformers = listOf(rotation) + model.deformers.map { d ->
                                    if (d.id != childId) d else when (d) {
                                        is Deformer.Warp -> d.copy(parent = rotation.id)
                                        is Deformer.Rotation -> d.copy(parent = rotation.id)
                                    }
                                },
                            ).withDerivedRenderRoot()
                        }
                    }
                    else -> {
                        // parent_of_selected: insert above the selected meshes (shared parent required).
                        val selected = edit.getValue("meshes").jsonArray.map { it.jsonPrimitive.content }.toSet()
                        val drawables = model.drawables.filter { it.id.raw in selected }
                        require(drawables.isNotEmpty() && drawables.size == selected.size)
                        require(drawables.map { it.parentDeformerId }.distinct().size == 1) {
                            "Select meshes with the same parent deformer"
                        }
                        val meshParent = drawables.first().parentDeformerId
                        val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId)
                            ?: meshParent?.let { p -> model.deformers.firstOrNull { it.id == p }?.partId }
                            ?: model.partByDrawable()[drawables.first().id]
                        require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }
                        val rotation = Deformer.Rotation(
                            DeformerId(id),
                            edit.getValue("name").jsonPrimitive.content,
                            meshParent,
                            partId,
                            baseAngle,
                            KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), RotationPivotForm(originX, originY, 0f, 1f)))),
                            handleLength = handleLength,
                        )
                        if (edit["preservePose"]?.jsonPrimitive?.booleanOrNull == true) {
                            RotationCreationSpace(originX, originY, baseAngle)
                                .wrap(model, rotation, remountDeformers = emptySet(), remountMeshes = selected)
                        } else {
                            model.copy(
                                deformers = listOf(rotation) + model.deformers,
                                drawables = model.drawables.map {
                                    if (it.id.raw in selected) it.copy(parentDeformerId = rotation.id) else it
                                },
                            ).withDerivedRenderRoot()
                        }
                    }
                }
            }
            "canvas_create_warp" -> {
                require(model.deformers.none { it.id.raw==id })
                val ids=edit.getValue("meshes").jsonArray.map { it.jsonPrimitive.content }.toSet()
                val drawables=model.drawables.filter { it.id.raw in ids }
                require(drawables.size==ids.size && drawables.all { it.mesh!=null })
                val addTo = edit["add_to"]?.jsonPrimitive?.contentOrNull ?: "parent_of_selected"
                val rows = edit["rows"]?.jsonPrimitive?.int ?: 5
                val cols = edit["columns"]?.jsonPrimitive?.int ?: 5
                require(rows in 1..32 && cols in 1..32) { "Warp divisions must be between 1 and 32" }

                if (addTo == "child_of_deformer" && ids.isEmpty()) {
                    val parentId = edit.getValue("parent_id").jsonPrimitive.content.let(::DeformerId)
                    val parent = model.deformers.singleOrNull { it.id == parentId }
                        ?: error("Parent deformer not found: ${parentId.raw}")
                    val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId) ?: parent.partId
                    require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }
                    val customBounds = edit["bounds"]?.jsonObject
                    val (x, y, w, h) = if (customBounds != null) {
                        listOf(
                            customBounds.getValue("x").jsonPrimitive.float,
                            customBounds.getValue("y").jsonPrimitive.float,
                            customBounds.getValue("w").jsonPrimitive.float,
                            customBounds.getValue("h").jsonPrimitive.float,
                        )
                    } else when (parent) {
                        is Deformer.Warp -> {
                            val pts = parent.geometryGrid?.cells?.firstOrNull()?.form?.controlPoints
                                ?: floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
                            val xs = pts.filterIndexed { i, _ -> i % 2 == 0 }
                            val ys = pts.filterIndexed { i, _ -> i % 2 == 1 }
                            listOf(xs.min(), ys.min(), (xs.max() - xs.min()).coerceAtLeast(1e-3f), (ys.max() - ys.min()).coerceAtLeast(1e-3f))
                        }
                        is Deformer.Rotation -> listOf(-50f, -50f, 100f, 100f)
                    }
                    require(listOf(x, y, w, h).all(Float::isFinite) && w > 1e-6f && h > 1e-6f)
                    val points = (0..rows).flatMap { r -> (0..cols).flatMap { c -> listOf(x+c*w/cols, y+r*h/rows) } }.toFloatArray()
                    val warp = Deformer.Warp(DeformerId(id), edit.getValue("name").jsonPrimitive.content, parentId, partId, rows, cols, true,
                        KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(points)))))
                    return model.copy(deformers = model.deformers + warp).withDerivedRenderRoot()
                }

                if (addTo == "parent_of_deformer") {
                    val childId = edit.getValue("deformer_id").jsonPrimitive.content.let(::DeformerId)
                    val child = model.deformers.singleOrNull { it.id == childId }
                        ?: error("Deformer not found: ${childId.raw}")
                    val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId) ?: child.partId
                    require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }
                    val customBounds = edit["bounds"]?.jsonObject
                    val (x, y, w, h) = if (customBounds != null) {
                        listOf(
                            customBounds.getValue("x").jsonPrimitive.float,
                            customBounds.getValue("y").jsonPrimitive.float,
                            customBounds.getValue("w").jsonPrimitive.float,
                            customBounds.getValue("h").jsonPrimitive.float,
                        )
                    } else {
                        when (child) {
                            is Deformer.Warp -> {
                                val pts = child.geometryGrid?.cells?.firstOrNull()?.form?.controlPoints
                                    ?: floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
                                val xs = pts.filterIndexed { i, _ -> i % 2 == 0 }
                                val ys = pts.filterIndexed { i, _ -> i % 2 == 1 }
                                val minX = xs.min(); val maxX = xs.max(); val minY = ys.min(); val maxY = ys.max()
                                val bw = (maxX - minX).coerceAtLeast(1e-3f); val bh = (maxY - minY).coerceAtLeast(1e-3f)
                                listOf(minX - bw * 0.05f, minY - bh * 0.05f, bw * 1.1f, bh * 1.1f)
                            }
                            is Deformer.Rotation -> {
                                val ox = child.geometryGrid?.cells?.firstOrNull()?.form?.originX ?: 0f
                                val oy = child.geometryGrid?.cells?.firstOrNull()?.form?.originY ?: 0f
                                listOf(ox - 50f, oy - 50f, 100f, 100f)
                            }
                        }
                    }
                    require(listOf(x, y, w, h).all(Float::isFinite) && w > 1e-6f && h > 1e-6f)
                    val points = (0..rows).flatMap { r -> (0..cols).flatMap { c -> listOf(x+c*w/cols, y+r*h/rows) } }.toFloatArray()
                    val warp = Deformer.Warp(DeformerId(id), edit.getValue("name").jsonPrimitive.content, child.parent, partId, rows, cols, true,
                        KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(points)))))
                    val remapped = model.deformers.map { d ->
                        if (d.id != childId) d else when (d) {
                            is Deformer.Warp -> {
                                val lattice = d.geometryGrid
                                lattice?.cells?.firstOrNull() ?: return@map d.copy(parent = warp.id)
                                d.copy(
                                    parent = warp.id,
                                    geometryGrid = lattice.let { grid ->
                                        KeyformGrid(grid.axes, grid.cells.map { cell ->
                                            KeyformCell(cell.coordinate, WarpLatticeForm(FloatArray(cell.form.controlPoints.size) { j ->
                                                if (j % 2 == 0) (cell.form.controlPoints[j] - x) / w else (cell.form.controlPoints[j] - y) / h
                                            }))
                                        })
                                    },
                                )
                            }
                            is Deformer.Rotation -> {
                                val ox = d.geometryGrid?.cells?.firstOrNull()?.form?.originX ?: 0f
                                val oy = d.geometryGrid?.cells?.firstOrNull()?.form?.originY ?: 0f
                                d.copy(
                                    parent = warp.id,
                                    geometryGrid = KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(),
                                        RotationPivotForm((ox - x) / w, (oy - y) / h, 0f, 1f)))),
                                )
                            }
                        }
                    }
                    return model.copy(deformers = remapped + warp).withDerivedRenderRoot()
                }

                require(ids.isNotEmpty()) { "Select at least one mesh" }
                require(drawables.map { it.parentDeformerId }.distinct().size==1) { "Select meshes with the same parent deformer" }

                val meshParent = drawables.first().parentDeformerId
                val parent = when (addTo) {
                    "specify_parent" -> edit["parent_id"]?.jsonPrimitive?.contentOrNull?.let(::DeformerId).also {
                        require(it == meshParent) { "Specified parent must match the selection's current parent" }
                    } ?: meshParent
                    else -> meshParent
                }
                val partId = edit["part_id"]?.jsonPrimitive?.contentOrNull?.let(::PartId)
                    ?: (parent?.let { p -> model.deformers.firstOrNull { it.id == p }?.partId })
                    ?: model.partByDrawable()[drawables.first().id]
                require(partId == null || model.parts.any { it.id == partId }) { "Part not found: $partId" }

                val customBounds = edit["bounds"]?.jsonObject
                // Honor an explicit placement box. Parent-Warp auto-alignment (RigWarpEdit) only runs when
                // the artist did not place a rectangle — otherwise the result diverges from the ghost.
                if (customBounds == null && parent != null && model.deformers.any { it.id == parent && it is Deformer.Warp }) {
                    val result = RigWarpEdit(id, edit.getValue("name").jsonPrimitive.content, parent.raw, ids.toList(), rows, cols).applyTo(model)
                    return if (partId != null && result.deformers.any { it.id.raw == id && it.partId != partId }) {
                        result.withDeformerPart(DeformerId(id), partId)
                    } else result
                }

                val strategy = edit["size_strategy"]?.jsonPrimitive?.contentOrNull ?: "selection_bounds"
                val (x, y, w, h) = if (customBounds != null) {
                    listOf(
                        customBounds.getValue("x").jsonPrimitive.float,
                        customBounds.getValue("y").jsonPrimitive.float,
                        customBounds.getValue("w").jsonPrimitive.float,
                        customBounds.getValue("h").jsonPrimitive.float,
                    )
                } else {
                    val basePositions = drawables.flatMap { d -> d.mesh!!.positions.toList() }.toFloatArray()
                    val baseBounds = RigGeometryTools.bounds(basePositions)
                    when (strategy) {
                        "keyform_envelope" -> {
                            val all = drawables.flatMap { d ->
                                val mesh = d.mesh!!
                                listOf(mesh.positions.toList()) + d.geometryGrid?.cells.orEmpty().map { cell ->
                                    mesh.positions.indices.map { mesh.positions[it] + cell.form.positionDeltas[it] }
                                }
                            }.flatten().toFloatArray()
                            val bounds = RigGeometryTools.bounds(all)
                            listOf(bounds[0] - bounds[2] * 0.05f, bounds[1] - bounds[3] * 0.05f, bounds[2] * 1.1f, bounds[3] * 1.1f)
                        }
                        "center_align" -> listOf(baseBounds[0], baseBounds[1], baseBounds[2], baseBounds[3])
                        else -> listOf(baseBounds[0] - baseBounds[2] * 0.05f, baseBounds[1] - baseBounds[3] * 0.05f, baseBounds[2] * 1.1f, baseBounds[3] * 1.1f)
                    }
                }
                require(listOf(x, y, w, h).all(Float::isFinite) && w > 1e-6f && h > 1e-6f) { "Warp bounds must have positive width and height" }
                val points = (0..rows).flatMap { r -> (0..cols).flatMap { c -> listOf(x+c*w/cols, y+r*h/rows) } }.toFloatArray()
                val warp = Deformer.Warp(DeformerId(id), edit.getValue("name").jsonPrimitive.content, parent, partId, rows, cols, true, KeyformGrid(emptyList(), listOf(KeyformCell(intArrayOf(), WarpLatticeForm(points)))))
                model.copy(deformers=model.deformers+warp,drawables=model.drawables.map { d -> if(d.id.raw !in ids)d else {
                    val mesh=d.mesh!!
                    d.copy(parentDeformerId=warp.id,mesh=DrawableMesh(FloatArray(mesh.positions.size) { j -> if(j%2==0)(mesh.positions[j]-x)/w else (mesh.positions[j]-y)/h },mesh.uvs,mesh.indices),
                        geometryGrid=d.geometryGrid?.let { grid -> KeyformGrid(grid.axes,grid.cells.map { cell -> KeyformCell(cell.coordinate,MeshDeltaForm(FloatArray(cell.form.positionDeltas.size) { j -> cell.form.positionDeltas[j]/if(j%2==0)w else h })) }) },
                        blendShapes=d.blendShapes.map { binding -> binding.copy(forms=binding.forms.map { form -> form?.let { MeshForm(FloatArray(it.positionDeltas.size) { j -> it.positionDeltas[j]/if(j%2==0)w else h },it.drawOrder,it.opacity,it.multiplyColor,it.screenColor) } }) })
                } }).withDerivedRenderRoot()
            }
            "canvas_geometry" -> {
                val kind = edit.getValue("kind").jsonPrimitive.content
                val key = edit.getValue("key").jsonObject.mapValues { it.value.jsonPrimitive.float }
                val explicitPose = edit["pose"]?.jsonObject?.mapValues { it.value.jsonPrimitive.float }
                val meshForAnchors = if (edit["mesh_baseline"] == null && kind !in setOf("warp", "rotation")) {
                    model.findDrawable(id)?.mesh
                } else null
                applyGeometryInternal(
                    model = model,
                    kind = kind,
                    id = id,
                    key = key,
                    explicitPose = explicitPose,
                    keepScale = edit["keep_scale"]?.jsonPrimitive?.booleanOrNull == true,
                    preserveImage = edit["preserve_image"]?.jsonPrimitive?.booleanOrNull,
                    preserveChildren = edit["preserve_children"]?.jsonPrimitive?.booleanOrNull == true,
                    pointsResolver = { basePoints ->
                        MeshSpatialResampler.resolveCanvasGeometryPoints(edit, basePoints, meshForAnchors)
                    },
                )
            }
            "canvas_topology" -> {
                val drawable = model.drawables.single { it.id.raw == id }
                val mesh = requireNotNull(drawable.mesh)
                val selected = edit.getValue("vertices").jsonArray.map { it.jsonPrimitive.int }.toSet()
                // Not `isNotEmpty`: the knife carries its anchors instead of a selection, and an
                // action that needs a selection answers null from CanvasTopology.build anyway.
                require(selected.all { it in 0 until mesh.vertexCount })
                val action = edit.getValue("action").jsonPrimitive.content
                // The op itself lives in CanvasTopology so the editor can ask it the same question - see
                // there for why the editor needs to know what an op makes before it is committed.
                val anchors = CanvasTopology.parseAnchors(edit["anchors"]?.jsonArray)
                val edges = edit["edges"]?.jsonArray?.map { pair ->
                    val values = pair.jsonArray
                    MeshElement.Edge.of(values[0].jsonPrimitive.int, values[1].jsonPrimitive.int)
                }?.toSet().orEmpty()
                val result = (CanvasTopology.build(mesh, action, selected, anchors, edges) { CanvasTopology.shapes(model, drawable.id) }
                    ?: throw RigRefusal(RigRefusal.Code.TOPOLOGY_REFUSED,
                        if (action in setOf("connect", "delete")) io.github.psd2live.i18n.tr(CanvasTopology.refusalKey(mesh, action, selected))
                        else "The $action operation does not apply to this selection", "mesh:$id")).edit
                var next = model.withMeshTopologyEdit(drawable.id, result)
                // Path anchors carry triangle indices. Rebind them before the old topology disappears.
                val paths = model.deformPaths.filter { it.drawableId == drawable.id }.associate { path ->
                    val positions = DeformPathTools.positions(path, mesh.positions)
                    path.id to path.copy(points = positions.mapIndexed { i, p -> DeformPathTools.bind(result.newMesh.positions, result.newMesh.indices, p.first, p.second, path.points[i].corner) })
                }
                next = next.copy(deformPaths = next.deformPaths.map { paths[it.id] ?: it })
                next
            }
            "canvas_create_glue" -> {
                val meshA = DrawableId(edit.getValue("mesh_a").jsonPrimitive.content)
                val meshB = DrawableId(edit.getValue("mesh_b").jsonPrimitive.content)
                require(meshA != meshB) { "Glue requires two different meshes" }
                require(model.drawables.any { it.id == meshA && it.mesh != null }) { "First mesh was not found" }
                require(model.drawables.any { it.id == meshB && it.mesh != null }) { "Second mesh was not found" }
                val parameters = edit["pose"]?.jsonObject?.map { ParameterId(it.key) to it.value.jsonPrimitive.float }?.toMap().orEmpty()
                val positions = io.github.psd2live.rig.model.RigDeformationEvaluator().evaluate(model, parameters).worldPositions
                val a = requireNotNull(positions[meshA]) { "First mesh is not visible at this pose" }
                val b = requireNotNull(positions[meshB]) { "Second mesh is not visible at this pose" }
                val distance = edit["distance"]?.jsonPrimitive?.float ?: 40f
                require(distance.isFinite() && distance > 0f) { "Glue distance must be positive" }
                val pairs = matchGluePairs(a, b, distance)
                require(pairs.isNotEmpty()) { "No nearby vertices to glue; increase the matching distance or move the meshes closer" }
                val replace = edit["replace"]?.jsonPrimitive?.booleanOrNull == true
                val samePair: (Glue) -> Boolean = { glue ->
                    (glue.meshA == meshA && glue.meshB == meshB) || (glue.meshA == meshB && glue.meshB == meshA)
                }
                val byId = model.glues.indexOfFirst { it.id != null && it.id == id }.takeIf { it >= 0 }
                val byPair = model.glues.indexOfFirst(samePair).takeIf { it >= 0 }
                val existing = if (replace) byPair ?: byId else {
                    require(byId == null) { "Glue ID already exists" }
                    require(byPair == null) { "Glue already exists between these meshes" }
                    null
                }
                if (existing != null) {
                    val prior = model.glues[existing]
                    val updated = prior.copy(meshA = meshA, meshB = meshB, pairs = pairs, id = prior.id ?: id)
                    model.copy(glues = model.glues.mapIndexed { index, glue -> if (index == existing) updated else glue })
                } else {
                    require(model.glues.none { it.id == id }) { "Glue ID already exists" }
                    require(model.glues.none(samePair)) { "Glue already exists between these meshes" }
                    model.copy(glues = model.glues + Glue(meshA, meshB, pairs, intensity = 1f, id = id))
                }
            }
            "canvas_glue_edit" -> applyGlueEdit(model, edit)
            else -> error("Unknown canvas operation")
        }
    }

    /**
     * One glue tool stroke. `brush` welds the stroked vertices into coincident pairs (see [weldGlueSeam]),
     * `remerge` drops the pairs under the stroke and welds them again (the whole outline when nothing was
     * stroked), `unglue` only drops pairs, and `weights` paints the weld weights. Meshes only ever change
     * the way the other Edit tools change them: inserts and UV-carrying slides, no keyform.
     */
    private fun applyGlueEdit(model: PuppetModel, edit: JsonObject): PuppetModel {
        val meshA = DrawableId(edit.getValue("mesh_a").jsonPrimitive.content)
        val meshB = DrawableId(edit.getValue("mesh_b").jsonPrimitive.content)
        require(meshA != meshB) { "Glue requires two different meshes" }
        val drawableA = requireNotNull(model.drawables.firstOrNull { it.id == meshA && it.mesh != null }) { "First mesh was not found" }
        val drawableB = requireNotNull(model.drawables.firstOrNull { it.id == meshB && it.mesh != null }) { "Second mesh was not found" }
        val action = edit["action"]?.jsonPrimitive?.content ?: "brush"
        val rawHitsA = edit["hits_a"]?.jsonArray?.map { it.jsonPrimitive.int }.orEmpty()
        val rawHitsB = edit["hits_b"]?.jsonArray?.map { it.jsonPrimitive.int }.orEmpty()
        val anchorsA = edit[MeshSpatialResampler.HITS_A_ANCHORS_KEY]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
        val anchorsB = edit[MeshSpatialResampler.HITS_B_ANCHORS_KEY]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
        val hitsA = MeshSpatialResampler.remapAnchoredVertices(rawHitsA, anchorsA, drawableA.mesh!!.positions)
        val hitsB = MeshSpatialResampler.remapAnchoredVertices(rawHitsB, anchorsB, drawableB.mesh!!.positions)
        val distance = edit["distance"]?.jsonPrimitive?.float ?: 40f
        require(distance.isFinite() && distance > 0f) { "Glue distance must be positive" }
        val parameters = edit["pose"]?.jsonObject?.map { ParameterId(it.key) to it.value.jsonPrimitive.float }?.toMap().orEmpty()
        val samePair: (Glue) -> Boolean = { glue ->
            (glue.meshA == meshA && glue.meshB == meshB) || (glue.meshA == meshB && glue.meshB == meshA)
        }
        val existing = model.glues.filter(samePair)
        fun oriented(glue: Glue, pair: GluePair) = if (glue.meshA != meshA)
            GluePair(pair.indexB, pair.indexA, pair.weightB, pair.weightA) else pair
        val prior = existing.flatMap { glue -> glue.pairs.map { oriented(glue, it) } }
        fun touched(pair: GluePair) = pair.indexA in hitsA || pair.indexB in hitsB
        fun transform(working: PuppetModel, update: (List<GluePair>) -> List<GluePair>): PuppetModel =
            working.copy(glues = working.glues.mapNotNull { glue ->
                if (!samePair(glue)) glue else {
                    val pairs = update(glue.pairs.map { oriented(glue, it) }).map { oriented(glue, it) }
                    if (pairs.isEmpty()) null else glue.copy(pairs = pairs)
                }
            })

        return when (action) {
            "weights" -> {
                require(existing.isNotEmpty()) { "No glue between these meshes" }
                val mode = when (edit["weight_mode"]?.jsonPrimitive?.content) {
                    "a" -> GlueWeightPaint.A
                    "b" -> GlueWeightPaint.B
                    else -> GlueWeightPaint.BALANCE
                }
                val delta = edit["delta"]?.jsonPrimitive?.float ?: 0.35f
                transform(model) { paintGlueWeights(it, hitsA, hitsB, mode, delta) }
            }
            "unglue" -> {
                require(existing.isNotEmpty()) { "No glue between these meshes" }
                transform(model) { it.filterNot(::touched) }
            }
            "brush", "remerge" -> {
                val whole = action == "remerge" && hitsA.isEmpty() && hitsB.isEmpty()
                val kept = when {
                    action == "brush" -> prior
                    whole -> emptyList()
                    else -> prior.filterNot(::touched)
                }
                val seedsA = if (whole) drawableA.mesh!!.let { outlineVertices(it.indices, it.vertexCount) } else hitsA
                val seedsB = if (whole) drawableB.mesh!!.let { outlineVertices(it.indices, it.vertexCount) } else hitsB
                val welded = weldGlueSeam(
                    model, meshA, meshB, seedsA, seedsB, parameters, distance,
                    occupiedA = kept.mapTo(HashSet()) { it.indexA },
                    occupiedB = kept.mapTo(HashSet()) { it.indexB },
                )
                val merged = kept + welded.pairs
                require(merged.isNotEmpty()) { "No vertices to glue here; brush where the two meshes overlap or raise the matching distance" }
                val retained = transform(welded.model) { pairs -> when {
                    action == "brush" -> pairs
                    whole -> emptyList()
                    else -> pairs.filterNot(::touched)
                } }
                if (welded.pairs.isEmpty()) retained else {
                    val requested = edit["id"]?.jsonPrimitive?.content
                    val id = requested?.takeIf { candidate -> retained.glues.none { it.id == candidate } }
                        ?: generateSequence(retained.glues.size) { it + 1 }.map { "Glue_${meshA.raw}_${meshB.raw}_$it" }
                            .first { candidate -> retained.glues.none { it.id == candidate } }
                    retained.copy(glues = retained.glues + Glue(meshA, meshB, welded.pairs, intensity = 1f, id = id))
                }
            }
            else -> error("Unknown glue action: $action")
        }
    }

    internal fun preserveWarpChildren(
        model: PuppetModel,
        oldWarp: Deformer.Warp,
        cpOld: FloatArray,
        cpNew: FloatArray,
        key: Map<String, Float>,
    ): PuppetModel {
        if (key.isNotEmpty()) {
            val children = model.drawables.filter { it.parentDeformerId == oldWarp.id && it.mesh != null }.map { "mesh" to it.id.raw } +
                model.deformers.filter { it.parent == oldWarp.id }.map { (if (it is Deformer.Warp) "warp" else "rotation") to it.id.raw }
            var result = model
            for ((kind, id) in children) {
                val axes = RigGeometryTools.geometry(model, kind, id, key).axes
                    .filter { it.parameterId.raw !in key }
                val values = axes.associate { it.parameterId.raw to it.keys.toList() }.toMutableMap()
                val written = HashSet<Map<String, Float>>()
                fun coordinates(sample: Boolean): List<Map<String, Float>> = values.entries.fold(listOf(key)) { poses, (parameter, keys) ->
                    val samples = if (sample) (keys + keys.zipWithNext { a, b -> listOf(.25f, .5f, .75f).map { a + (b - a) * it } }.flatten()).sorted() else keys
                    require(poses.size.toLong() * samples.size <= 16384) { "Keeping child appearance requires too many keyforms; simplify the child parameter grid first" }
                    poses.flatMap { coordinate -> samples.map { coordinate + (parameter to it) } }
                }
                val inverseTolerance = warpInverseToleranceSquared(cpNew)
                val toleranceSquared = inverseTolerance * 4f
                val remapTolerance = inverseTolerance * 1e-4f
                val scratch = FloatArray(2)
                var fitted = false
                for (iteration in 0..10) {
                    for (coordinate in coordinates(false)) {
                        if (!written.add(coordinate)) continue
                        val geometry = RigGeometryTools.geometry(model, kind, id, coordinate)
                        val points = warpRemapPoints(cpOld, cpNew, oldWarp.columns, oldWarp.rows, oldWarp.isQuadTransform,
                            geometry.points, scratch, remapTolerance)
                        result = apply(result, buildJsonObject {
                            put("op", "canvas_geometry"); put("kind", kind); put("id", id)
                            put("key", JsonObject(coordinate.mapValues { JsonPrimitive(it.value) }))
                            put("points", JsonArray(points.map(::JsonPrimitive)))
                        })
                    }
                    val additions = values.keys.associateWith { sortedSetOf<Float>() }
                    var mismatch = false
                    for (coordinate in coordinates(true)) {
                        val original = RigGeometryTools.geometry(model, kind, id, coordinate).points
                        val adjusted = RigGeometryTools.geometry(result, kind, id, coordinate).points
                        val differs = original.indices.step(2).any { i ->
                            warpApply(cpOld, oldWarp.columns, oldWarp.rows, oldWarp.isQuadTransform, original[i], original[i + 1], scratch, 0)
                            val x = scratch[0]; val y = scratch[1]
                            warpApply(cpNew, oldWarp.columns, oldWarp.rows, oldWarp.isQuadTransform, adjusted[i], adjusted[i + 1], scratch, 0)
                            val dx = x - scratch[0]; val dy = y - scratch[1]
                            dx * dx + dy * dy > toleranceSquared
                        }
                        if (differs) {
                            mismatch = true
                            for ((parameter, keys) in values) {
                                val value = coordinate.getValue(parameter)
                                if (value in keys) continue
                                val lower = keys.lastOrNull { it < value } ?: continue
                                val upper = keys.firstOrNull { it > value } ?: continue
                                // A global 0.005 key step keeps added keys from overlapping the evaluator's EPS_KEY snap window.
                                val step = 0.005f
                                val rounded = kotlin.math.round(value / step) * step
                                val candidates = listOf(rounded) + (1..4).flatMap { listOf(rounded + it * step, rounded - it * step) }
                                fun fits(c: Float) = c > lower && c < upper && keys.none { abs(it - c) < 0.0016f }
                                val candidate = candidates.firstOrNull(::fits) ?: value.takeIf(::fits) ?: continue
                                additions.getValue(parameter).add(candidate)
                            }
                        }
                    }
                    if (!mismatch) { fitted = true; break }
                    require(additions.values.any { it.isNotEmpty() }) { "Cannot preserve child appearance under this warp edit" }
                    additions.forEach { (parameter, added) -> values[parameter] = (values.getValue(parameter) + added).sorted() }
                }
                require(fitted) { "Keeping child appearance did not converge; reduce the parent deformation" }

            }
            val before = model.copy(deformers = model.deformers.map { if (it.id == oldWarp.id) oldWarp else it })
            WarpChildPreservation.verify(before, result, oldWarp.id, key, warpInverseToleranceSquared(cpNew) * 4f)
            return result
        }
        val cols = oldWarp.columns
        val rows = oldWarp.rows
        val bilinear = oldWarp.isQuadTransform
        val tolSq = warpInverseToleranceSquared(cpNew)
        val scratch = FloatArray(2)

        val updatedDrawables = model.drawables.map { d ->
            val mesh = d.mesh
            if (d.parentDeformerId != oldWarp.id || mesh == null) d else {
                if (key.isEmpty()) {
                    val newPositions = warpRemapPoints(cpOld, cpNew, cols, rows, bilinear, mesh.positions, scratch, tolSq)
                    val newGrid = d.geometryGrid?.let { grid ->
                        KeyformGrid(grid.axes, grid.cells.map { cell ->
                            val deltas = cell.form.positionDeltas
                            val newDeltas = FloatArray(deltas.size)
                            for (i in deltas.indices step 2) {
                                val uKeyed = mesh.positions[i] + deltas[i]
                                val vKeyed = mesh.positions[i + 1] + deltas[i + 1]
                                val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, uKeyed, vKeyed, scratch, tolSq)
                                newDeltas[i] = nu - newPositions[i]
                                newDeltas[i + 1] = nv - newPositions[i + 1]
                            }
                            KeyformCell(cell.coordinate, MeshDeltaForm(newDeltas))
                        })
                    }
                    val newBlendShapes = d.blendShapes.map { binding ->
                        binding.copy(forms = binding.forms.map { form ->
                            form?.let { f ->
                                val deltas = f.positionDeltas
                                val newDeltas = FloatArray(deltas.size)
                                for (i in deltas.indices step 2) {
                                    val uBlend = mesh.positions[i] + deltas[i]
                                    val vBlend = mesh.positions[i + 1] + deltas[i + 1]
                                    val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, uBlend, vBlend, scratch, tolSq)
                                    newDeltas[i] = nu - newPositions[i]
                                    newDeltas[i + 1] = nv - newPositions[i + 1]
                                }
                                MeshForm(newDeltas, f.drawOrder, f.opacity, f.multiplyColor, f.screenColor)
                            }
                        })
                    }
                    d.copy(mesh = DrawableMesh(newPositions, mesh.uvs, mesh.indices), geometryGrid = newGrid, blendShapes = newBlendShapes)
                } else {
                    val grid = d.geometryGrid
                    if (grid != null && grid.axes.isNotEmpty()) {
                        val axisMap = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to idx }.toMap()
                        val targetCoord = if (axisMap.keys.all { it in key }) {
                            IntArray(grid.axes.size) { axisIndex ->
                                val axis = grid.axes[axisIndex]
                                val paramVal = key[axis.parameterId.raw] ?: 0f
                                axis.keys.indexOfFirst { abs(it - paramVal) < 1e-4f }
                            }
                        } else null

                        if (targetCoord != null && targetCoord.all { it >= 0 }) {
                            val newCells = grid.cells.map { cell ->
                                if (!cell.coordinate.contentEquals(targetCoord)) cell else {
                                    val deltas = cell.form.positionDeltas
                                    val newDeltas = FloatArray(deltas.size)
                                    for (i in deltas.indices step 2) {
                                        val uKeyed = mesh.positions[i] + deltas[i]
                                        val vKeyed = mesh.positions[i + 1] + deltas[i + 1]
                                        val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, uKeyed, vKeyed, scratch, tolSq)
                                        newDeltas[i] = nu - mesh.positions[i]
                                        newDeltas[i + 1] = nv - mesh.positions[i + 1]
                                    }
                                    KeyformCell(cell.coordinate, MeshDeltaForm(newDeltas))
                                }
                            }
                            d.copy(geometryGrid = KeyformGrid(grid.axes, newCells))
                        } else d
                    } else d
                }
            }
        }

        val updatedDeformers = model.deformers.map { def ->
            if (def.parent != oldWarp.id) def else when (def) {
                is Deformer.Rotation -> {
                    val newGrid = def.geometryGrid?.let { grid ->
                        KeyformGrid(grid.axes, grid.cells.map { cell ->
                            val shouldRemap = if (key.isEmpty()) true else {
                                if (grid.axes.isEmpty()) false else {
                                    val axisMap = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to idx }.toMap()
                                    axisMap.keys.all { it in key && abs(grid.axes[axisMap[it]!!].keys[cell.coordinate[axisMap[it]!!]] - (key[it] ?: 0f)) < 1e-4f }
                                }
                            }
                            if (!shouldRemap) cell else {
                                val (nu, nv) = warpRemapPoint(cpOld, cpNew, cols, rows, bilinear, cell.form.originX, cell.form.originY, scratch, tolSq)
                                val disp = -0.1f
                                warpApply(cpOld, cols, rows, bilinear, cell.form.originX, cell.form.originY, scratch, 0)
                                val oxOld = scratch[0]; val oyOld = scratch[1]
                                warpApply(cpOld, cols, rows, bilinear, cell.form.originX, cell.form.originY + disp, scratch, 0)
                                val aOld = atan2(scratch[1] - oyOld, scratch[0] - oxOld)

                                warpApply(cpNew, cols, rows, bilinear, nu, nv, scratch, 0)
                                val oxNew = scratch[0]; val oyNew = scratch[1]
                                warpApply(cpNew, cols, rows, bilinear, nu, nv + disp, scratch, 0)
                                val aNew = atan2(scratch[1] - oyNew, scratch[0] - oxNew)

                                var deltaAngle = (aNew - aOld) * 180f / PI.toFloat()
                                while (deltaAngle > 180f) deltaAngle -= 360f
                                while (deltaAngle < -180f) deltaAngle += 360f

                                KeyformCell(cell.coordinate, RotationPivotForm(nu, nv, cell.form.angle - deltaAngle, cell.form.scale))
                            }
                        })
                    }
                    def.copy(geometryGrid = newGrid)
                }
                is Deformer.Warp -> {
                    val newGrid = def.geometryGrid?.let { grid ->
                        KeyformGrid(grid.axes, grid.cells.map { cell ->
                            val shouldRemap = if (key.isEmpty()) true else {
                                if (grid.axes.isEmpty()) false else {
                                    val axisMap = grid.axes.mapIndexed { idx, axis -> axis.parameterId.raw to idx }.toMap()
                                    axisMap.keys.all { it in key && abs(grid.axes[axisMap[it]!!].keys[cell.coordinate[axisMap[it]!!]] - (key[it] ?: 0f)) < 1e-4f }
                                }
                            }
                            if (!shouldRemap) cell else {
                                val newCp = warpRemapPoints(cpOld, cpNew, cols, rows, bilinear, cell.form.controlPoints, scratch, tolSq)
                                KeyformCell(cell.coordinate, WarpLatticeForm(newCp))
                            }
                        })
                    }
                    def.copy(geometryGrid = newGrid)
                }
            }
        }

        return model.copy(drawables = updatedDrawables, deformers = updatedDeformers)
    }
}
