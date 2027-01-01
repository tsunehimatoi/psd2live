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

/** The mode the stroke in hand runs in, or the one a press right now would start. */
internal fun CanvasEditor.weightStrokeModeShownImpl() : WeightPaintMode =
    if (weightStroking) weightStrokeMode else WeightPaint.effective(weightPaintMode, weightAltHeld)

/**
 * The two meshes glue will bind. The primary (last selected) mesh is B unless [glueSwapped].
 * Null unless the selection is exactly two art meshes.
 */
internal fun CanvasEditor.glueMeshPairImpl() : Pair<String, String>? {
    val meshes = selectedMeshIds()
    if (meshes.size != 2) return null
    val (first, second) = meshes
    return if (glueSwapped) second to first else first to second
}

internal fun CanvasEditor.glueAlreadyBoundImpl() : Boolean {
    val (meshA, meshB) = glueMeshPair() ?: return false
    return model.glues.any { glue ->
        (glue.meshA.raw == meshA && glue.meshB.raw == meshB) ||
            (glue.meshA.raw == meshB && glue.meshB.raw == meshA)
    }
}

internal fun CanvasEditor.swapGlueEndsImpl() {
    if (glueMeshPair() == null) return
    glueSwapped = !glueSwapped
}

/**
 * Enter / Create glue: welds the two outlines wherever they overlap or come within the matching
 * distance. Existing pairs are kept, so this also extends an existing glue.
 */
internal fun CanvasEditor.applyGlueImpl() {
    val pair = glueMeshPair()
    if (pair == null) {
        error = tr("editor.glueNeedTwo", glueMeshCount())
        return
    }
    if (gluePreviewPoints().isEmpty()) {
        error = tr("editor.glueNoPairs")
        return
    }
    error = null
    // Welds are made where the meshes rest; the preview the user confirmed is shown there first.
    if (viewModel.snapPoseToDefaults { applyGlue() }) return
    commitGlueEdit("brush", glueOutline(pair.first), glueOutline(pair.second))
}

/** Ctrl+G in edit mode: glue the vertices selected on the primary mesh to the other mesh. */
internal fun CanvasEditor.glueSelectedVerticesImpl() {
    if (hierarchyMode != EditHierarchyMode.EDIT) return
    val pair = glueMeshPair()
    if (pair == null) {
        error = tr("editor.glueNeedTwo", glueMeshCount())
        return
    }
    // Both meshes are edited together, so the selection on either side takes part.
    val hitsA = selection[pair.first].orEmpty()
    val hitsB = selection[pair.second].orEmpty()
    if (hitsA.isEmpty() && hitsB.isEmpty()) {
        error = tr("editor.glueNoVertexSelection")
        return
    }
    if (viewModel.snapPoseToDefaults { glueSelectedVertices() }) return
    commitGlueEdit("brush", hitsA, hitsB)
}

/** Drops every pair and welds both outlines again from scratch. */
internal fun CanvasEditor.remergeGlueImpl() {
    if (glueMeshPair() == null) {
        error = tr("editor.glueNeedTwo", glueMeshCount())
        return
    }
    error = null
    if (viewModel.snapPoseToDefaults { remergeGlue() }) return
    commitGlueEdit("remerge", emptySet(), emptySet())
}

internal fun CanvasEditor.commitGlueEdit(action: String, hitsA: Set<Int>, hitsB: Set<Int>) {
    val (a, b) = glueMeshPair() ?: return
    val existingId = model.glues.firstOrNull { glue ->
        (glue.meshA.raw == a && glue.meshB.raw == b) || (glue.meshA.raw == b && glue.meshB.raw == a)
    }?.id
    val delta = (if (glueErasing) -1f else 1f) * strength.coerceIn(0.05f, 1f)
    val mode = when (glueWeightMode) {
        GlueWeightMode.A -> "a"
        GlueWeightMode.B -> "b"
        GlueWeightMode.BALANCE -> "balance"
    }
    val cmd = buildJsonObject {
        // A new Glue is named by the edit from its mesh pair (WorkspaceCanvasWeightEdits).
        existingId?.let { put("id", it) }
        put("action", action)
        put("mesh_a", a)
        put("mesh_b", b)
        put("distance", glueDistance)
        put("weight_mode", mode)
        put("delta", delta)
        put("hits_a", JsonArray(hitsA.sorted().map(::JsonPrimitive)))
        put("hits_b", JsonArray(hitsB.sorted().map(::JsonPrimitive)))
    }
    commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("canvas_glue_edit", cmd))
}

internal fun CanvasEditor.commitWeightOperation(operation: io.github.psd2live.application.WorkspaceDocumentOperation, localPreview: PuppetModel? = null) {
    if (!editable) return
    val expected = gestureState ?: viewModel.currentWorkspaceState() ?: return
    val base = editSource ?: return
    val generation = state.projectOpenGeneration
    try {
        val isPrimitive = operation.operation in io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.supported
        preview = localPreview ?: if (!isPrimitive) SceneCommandApplier.compile(base,
            io.github.psd2live.application.WorkspaceCanvasWeightEdits.commands(base, operation)).first else base
        busy = true; error = null
        val submitted = if (operation.operation == "vertex_group_paint") operation.copy(request =
            JsonObject(operation.request + ("auto_bake" to JsonPrimitive(viewModel.simulationAutoBake.value)))) else operation
        viewModel.saveDocumentEdits(expected, "Edited canvas weights", listOf(submitted)) { failure ->
            if (state.projectOpenGeneration != generation) return@saveDocumentEdits
            busy = false; preview = null; pending = null; gestureState = null; error = failure
            endTransformBox()
        }
    } catch (failure: Exception) {
        error = failure.message; preview = null; pending = null; gestureState = null; endTransformBox()
    }
}

internal fun CanvasEditor.glueOutline(drawableId: String) : Set<Int> {
    val mesh = model.drawables.firstOrNull { it.id.raw == drawableId }?.mesh ?: return emptySet()
    return io.github.psd2live.core.outlineVertices(mesh.indices, mesh.vertexCount)
}

/** Per-vertex weld weight of one mesh, for the texture wash. Null when the mesh is not glued. */
internal fun CanvasEditor.glueWeightsImpl(drawableId: String) : FloatArray? {
    val id = io.github.psd2live.rig.model.DrawableId(drawableId)
    if (model.glues.none { it.meshA == id || it.meshB == id }) return null
    val mesh = model.drawables.firstOrNull { it.id == id }?.mesh ?: return null
    return io.github.psd2live.core.glueVertexWeights(model, id, mesh.vertexCount)
}

internal fun CanvasEditor.glueRoleColorImpl(drawableId: String) : androidx.compose.ui.graphics.Color? = when (drawableId) {
    glueMeshPair()?.first -> GlueColorA
    glueMeshPair()?.second -> GlueColorB
    else -> null
}

/**
 * Each edited mesh's own colour while Edit holds more than one, so overlapping meshes never read as
 * one; glued points take [GlueColorWeld], a third colour. Empty for a single mesh, which keeps the
 * accent. The first two follow the glue sides A and B, swap included.
 */
internal fun CanvasEditor.editMeshColorsImpl() : Map<String, androidx.compose.ui.graphics.Color> {
    val meshes = editMeshTargets()
    if (meshes.size < 2) return emptyMap()
    val pair = glueMeshPair()
    return meshes.withIndex().associate { (index, t) ->
        t.id to (glueRoleColor(t.id).takeIf { pair != null } ?: EditMeshPalette[index % EditMeshPalette.size])
    }
}

internal fun CanvasEditor.layerIdForDrawable(drawableId: String) : String? =
    state.previewModel?.rig?.layerIdByDrawableId[drawableId]

/** [drawableId]'s group of the brushed kind: the first one, as the simulation reads it. */
internal fun CanvasEditor.paintedGroup(drawableId: String) : VertexGroup? =
    model.vertexGroups.firstOrNull { it.drawableId.raw == drawableId && it.kind == weightGroupKind }

/** The name [drawableId]'s group of the brushed kind has, or gets: the kind's own, numbered past other kinds' groups. */
internal fun CanvasEditor.paintedGroupName(drawableId: String) : String = paintedGroup(drawableId)?.name ?: run {
    val taken = model.vertexGroups.filter { it.drawableId.raw == drawableId }.mapTo(HashSet()) { it.name }
    val stem = weightGroupKind.jsonName
    if (stem !in taken) stem else generateSequence(2) { it + 1 }.map { "$stem$it" }.first { it !in taken }
}

/** Active mesh targets for Weight Binding: single/selected meshes, plus overlapping meshes when Cross-Layer Sync is on. */
internal fun CanvasEditor.weightBindingMeshTargetsImpl() : List<CanvasTarget> {
    val base = editMeshTargets()
    if (!weightSyncCrossLayer || base.isEmpty()) return base
    val primary = base.first()
    val overlappingIds = io.github.psd2live.application.WorkspaceDeformPrimitiveEdits
        .findOverlappingMeshes(model, DrawableId(primary.id), weightPose(model))
    val byId = LinkedHashMap<String, CanvasTarget>()
    for (t in base) byId[t.id] = t
    for (id in overlappingIds) {
        if (id.raw in byId) continue
        val layerId = layerIdForDrawable(id.raw) ?: id.raw
        target(model, layerId, null)?.takeIf { it.kind == "mesh" }?.let { byId[it.id] = it }
    }
    return byId.values.toList()
}

/** Switch directly into unified Weight Binding targeting a Bone, DeformerChain, or Simulation group. */
internal fun CanvasEditor.openUnifiedWeightBindingImpl(drawableId: String?, sourceKind: WeightBindingSourceKind, sourceId: String?, influenceId: String?, crossLayerSync: Boolean) {
    if (drawableId != null) {
        val layerId = layerIdForDrawable(drawableId) ?: drawableId
        selectLayer(layerId)
    }
    weightBindingSourceKind = sourceKind
    weightBindingSourceId = sourceId
    weightBindingInfluenceId = influenceId
    weightInfluenceBlendMode = if (sourceKind == WeightBindingSourceKind.BONE) InfluenceBlendMode.SKIN_DQS else InfluenceBlendMode.WEIGHTED_SUM
    weightSyncCrossLayer = crossLayerSync
    setHierarchyMode(EditHierarchyMode.SIMULATE)
    tool = CanvasTool.WEIGHT_PAINT
}

/** Remove a DeformInfluence from [drawableId]. */
internal fun CanvasEditor.removeMeshInfluenceImpl(drawableId: String, influenceId: String?, sourceKind: WeightBindingSourceKind, sourceId: String?) {
    val req = buildJsonObject {
        put("mesh_id", drawableId)
        if (influenceId != null) put("id", influenceId)
        put("source_kind", sourceKind.apiName)
        if (sourceId != null) put("source_id", sourceId) else put("source_id", JsonNull)
    }
    commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
        io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_DELETE,
        req,
    ))
}

internal fun CanvasEditor.activeInfluenceSource() : InfluenceSource? = when (weightBindingSourceKind) {
    WeightBindingSourceKind.SIMULATION -> null
    WeightBindingSourceKind.BONE -> weightBindingSourceId?.let { InfluenceSource.Bone(BoneId(it)) }
    WeightBindingSourceKind.DEFORMER_CHAIN -> InfluenceSource.DeformerChain(weightBindingSourceId?.let(::DeformerId))
}

/** [drawableId]'s current weights in the active Weight Binding target (simulation group or DeformInfluence). */
internal fun CanvasEditor.vertexGroupWeightsImpl(drawableId: String) : FloatArray? {
    val drawable = model.drawables.firstOrNull { it.id.raw == drawableId } ?: return null
    val mesh = drawable.mesh ?: return null
    if (weightBindingSourceKind == WeightBindingSourceKind.SIMULATION) {
        return paintedGroup(drawableId)?.weights?.takeIf { it.size == mesh.vertexCount }
    }
    val source = activeInfluenceSource() ?: return null
    val influence = drawable.influences.firstOrNull { infl ->
        (weightBindingInfluenceId != null && infl.id == weightBindingInfluenceId) || infl.source == source
    } ?: return null
    return io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.existingDenseWeights(influence, mesh.vertexCount)
}

/** What [drawableId]'s group or influence becomes when the current stroke or gradient is released. */
internal fun CanvasEditor.paintedWeightsImpl(drawableId: String) : FloatArray? {
    val reach = weightStroke[drawableId] ?: return vertexGroupWeights(drawableId)
    val base = vertexGroupWeights(drawableId) ?: FloatArray(reach.size)
    val neighbors = if (weightStrokeMode == WeightPaintMode.SMOOTH) {
        weightBindingMeshTargets().firstOrNull { it.id == drawableId }?.let(::neighbors)
    } else null
    return WeightPaint.apply(base, reach, weightStrokeMode, strength, neighbors)
}

/** The weight brush's tip, in screen pixels. */
internal fun CanvasEditor.weightTip() = io.github.psd2live.core.CanvasBrushTip(radius, hardness,
    io.github.psd2live.core.CanvasBrushShape.valueOf(brushShape.name), brushAngle, brushAspect,
    io.github.psd2live.core.CanvasBrushFalloff.valueOf(brushFalloff.name))

internal fun CanvasEditor.weightCanvasPoint(pos: Offset, viewport: CanvasViewport) =
    io.github.psd2live.core.CanvasBrushPoint(viewport.canvasX(pos.x), viewport.canvasY(pos.y))

internal fun CanvasEditor.weightPose(source: PuppetModel) : Map<String, Float> = weightStrokePose ?: pose.mapNotNull { (id, value) ->
    source.parameters.firstOrNull { it.id.raw == id }?.let {
        id to (if (value.isFinite()) value else it.default).coerceIn(it.min, it.max)
    }
}.toMap()

/** How strongly a dab from [from] to [to] reaches each vertex of each active Weight Binding mesh. */
internal fun CanvasEditor.weightReach(from: Offset, to: Offset, viewport: CanvasViewport) : Map<String, FloatArray> {
    val targets = weightBindingMeshTargets()
    if (targets.isEmpty()) return emptyMap()
    val source = preview ?: editSource ?: return emptyMap()
    val surfaces = io.github.psd2live.core.CanvasWeightAuthoring.surfaces(source,
        targets.map { DrawableId(it.id) }, weightPose(source), connectedOnly)
    val reached = io.github.psd2live.core.canvasBrushWeights(surfaces, weightCanvasPoint(from, viewport),
        weightCanvasPoint(to, viewport), weightTip(), connectedOnly)
    return targets.indices.associate { targets[it].id to reached[it] }
}

/**
 * What a press at the pointer would reach right now, for the hover preview. Nothing while a stroke or a
 * gradient is in hand: those show their own result.
 */
internal fun CanvasEditor.weightBrushPreviewImpl(viewport: CanvasViewport) : Map<String, FloatArray> {
    if (tool != CanvasTool.WEIGHT_PAINT || weightStroking || weightGradient != null) return emptyMap()
    val center = cursor ?: return emptyMap()
    return weightReach(center, center, viewport).filterValues { w -> w.any { it > 0.0001f } }
}

/** The vertex nearest the pointer on the edited meshes and its weight, for the readout beside the cursor. */
internal fun CanvasEditor.weightUnderCursorImpl(viewport: CanvasViewport) : Pair<Offset, Float>? {
    val center = cursor ?: return null
    var best: Pair<Offset, Float>? = null
    var bestDistance = WEIGHT_READOUT_REACH_PX
    for (t in weightBindingMeshTargets()) {
        val weights = paintedWeights(t.id)
        val points = screen(t.geometry.points, t, viewport)
        for (i in points.indices) {
            val d = (points[i] - center).getDistance()
            if (d < bestDistance) {
                bestDistance = d
                best = points[i] to (weights?.getOrNull(i) ?: 0f)
            }
        }
    }
    return best
}

internal fun CanvasEditor.beginWeightTool(pos: Offset, viewport: CanvasViewport, shift: Boolean, alt: Boolean, ctrl: Boolean) : Boolean {
    if (editMeshTargets().isEmpty()) {
        error = tr("editor.weightNeedMesh")
        return true
    }
    weightStrokeMode = WeightPaint.effective(weightPaintMode, alt)
    weightStroke = emptyMap()
    weightStrokePoints.clear()
    weightStrokePose = null
    weightStrokePose = weightPose(model).toMap()
    weightStroking = true
    dragging = true
    if (tool == CanvasTool.WEIGHT_GRADIENT) {
        weightGradient = pos to pos
        pendingBrushObjectPick = resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
    } else {
        accumulateWeightStroke(pos, pos, viewport)
        pendingBrushObjectPick = if (weightStroke.isEmpty()) {
            resolvePendingBrushArtMeshPick(pos, viewport, shift, alt, ctrl)
        } else null
    }
    return true
}

internal fun CanvasEditor.dragWeightTool(from: Offset, to: Offset, viewport: CanvasViewport) {
    val gradient = weightGradient
    if (gradient == null) {
        accumulateWeightStroke(from, to, viewport)
        return
    }
    weightGradient = gradient.first to to
    val targets = weightBindingMeshTargets()
    val source = preview ?: editSource ?: return
    val surfaces = io.github.psd2live.core.CanvasWeightAuthoring.surfaces(source,
        targets.map { DrawableId(it.id) }, weightPose(source), connected = false)
    weightStroke = targets.indices.associate { at ->
        targets[at].id to io.github.psd2live.core.CanvasWeightAuthoring.gradient(
            surfaces[at].points,
            weightCanvasPoint(gradient.first, viewport), weightCanvasPoint(to, viewport))
    }
}

internal fun CanvasEditor.accumulateWeightStroke(from: Offset, to: Offset, viewport: CanvasViewport) {
    if (weightStrokePoints.isEmpty()) weightStrokePoints += weightCanvasPoint(from, viewport)
    val nextPoint = weightCanvasPoint(to, viewport)
    if (weightStrokePoints.size == 1 || weightStrokePoints.last() != nextPoint) weightStrokePoints += nextPoint
    val reached = weightReach(from, to, viewport)
    val next = weightStroke.toMutableMap()
    for ((id, w) in reached) {
        if (w.none { it > 0f }) continue
        val merged = next[id]?.copyOf() ?: FloatArray(w.size)
        for (i in 0 until minOf(merged.size, w.size)) merged[i] = maxOf(merged[i], w[i])
        next[id] = merged
    }
    weightStroke = next
}

internal fun CanvasEditor.commitWeightStroke() {
    val targets = weightBindingMeshTargets().map { it.id }
    val vp = viewport ?: return
    val gradient = weightGradient
    val points = weightStrokePoints.toList()
    val strokePose = weightPose(model)
    fun point(p: io.github.psd2live.core.CanvasBrushPoint) = JsonArray(listOf(JsonPrimitive(p.x), JsonPrimitive(p.y)))
    if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
        val request = buildJsonObject {
            put("action", if (gradient == null) "brush" else "gradient")
            put("targets", JsonArray(targets.map(::JsonPrimitive)))
            put("source_kind", weightBindingSourceKind.apiName)
            if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
            weightBindingInfluenceId?.let { put("influence_id", it) }
            put("blend_mode", weightInfluenceBlendMode.name.lowercase())
            put("intensity", weightInfluenceIntensity.coerceIn(0f, 1f))
            put("cross_layer_sync", weightSyncCrossLayer)
            put("mode", weightStrokeMode.name.lowercase()); put("strength", strength)
            put("pose", JsonObject(strokePose.mapValues { JsonPrimitive(it.value) }))
            if (gradient == null) {
                val (field, batches) = io.github.psd2live.core.CanvasWeightStroke.encode(points)
                put(field, batches); put("radius", radius); put("hardness", hardness)
                put("shape", brushShape.name.lowercase()); put("angle", brushAngle); put("aspect", brushAspect)
                put("falloff", brushFalloff.name.lowercase()); put("connected_only", connectedOnly)
            } else {
                put("from", point(weightCanvasPoint(gradient.first, vp)))
                put("to", point(weightCanvasPoint(gradient.second, vp)))
            }
        }
        weightStroke = emptyMap()
        weightGradient = null
        weightStrokePoints.clear()
        weightStrokePose = null
        if (targets.isEmpty() || (gradient == null && points.isEmpty())) return
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
            io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
            buildJsonObject { put("edit", request) },
        ))
        return
    }
    val request = buildJsonObject {
        put("action", if (gradient == null) "brush" else "gradient")
        put("targets", JsonArray(targets.map(::JsonPrimitive))); put("kind", weightGroupKind.jsonName)
        put("mode", weightStrokeMode.name.lowercase()); put("strength", strength)
        put("pose", JsonObject(strokePose.mapValues { JsonPrimitive(it.value) }))
        if (gradient == null) {
            val (field, batches) = io.github.psd2live.core.CanvasWeightStroke.encode(points)
            put(field, batches); put("radius", radius); put("hardness", hardness)
            put("shape", brushShape.name.lowercase()); put("angle", brushAngle); put("aspect", brushAspect)
            put("falloff", brushFalloff.name.lowercase()); put("connected_only", connectedOnly)
        } else { put("from", point(weightCanvasPoint(gradient.first, vp))); put("to", point(weightCanvasPoint(gradient.second, vp))) }
    }
    // The live gesture already computed coverage. Keep its materialized preview while the
    // background transaction validates/replays the request against the captured workspace state.
    val local = targets.fold(model) { current, id ->
        val values = paintedWeights(id) ?: return@fold current
        if (paintedGroup(id) == null && values.none { it > 0f }) return@fold current
        val group = VertexGroup(paintedGroupName(id), DrawableId(id), weightGroupKind, values)
        SceneCommandApplier.applyVertexGroup(current, SceneCommandApplier.encodeVertexGroup(group))
    }
    weightStroke = emptyMap()
    weightGradient = null
    weightStrokePoints.clear()
    weightStrokePose = null
    if (targets.isEmpty() || (gradient == null && points.isEmpty())) return
    commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("vertex_group_paint", buildJsonObject { put("edit", request) }), local)
}

/** Fills or clears the brushed group or influence on every active Weight Binding mesh at once. */
internal fun CanvasEditor.fillVertexGroupImpl(value: Float) {
    val targets = weightBindingMeshTargets()
    if (targets.isEmpty()) return
    if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
            io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
            buildJsonObject {
                put("edit", buildJsonObject {
                    put("action", if (value <= 0f) "clear" else "fill")
                    if (value > 0f) put("value", value.coerceIn(0f, 1f))
                    put("targets", JsonArray(targets.map { JsonPrimitive(it.id) }))
                    put("source_kind", weightBindingSourceKind.apiName)
                    if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
                    weightBindingInfluenceId?.let { put("influence_id", it) }
                    put("blend_mode", weightInfluenceBlendMode.name.lowercase())
                    put("intensity", weightInfluenceIntensity.coerceIn(0f, 1f))
                    put("cross_layer_sync", weightSyncCrossLayer)
                })
            },
        ))
        return
    }
    val commands = targets.mapNotNull { t ->
        val mesh = model.drawables.firstOrNull { it.id.raw == t.id }?.mesh ?: return@mapNotNull null
        SceneCommandApplier.encodeVertexGroup(VertexGroup(paintedGroupName(t.id), DrawableId(t.id), weightGroupKind, FloatArray(mesh.vertexCount) { value.coerceIn(0f, 1f) }))
    }
    if (commands.isEmpty()) return
    gestureState = null
    commitBatch(commands)
}

/** Flips the brushed group or influence (w -> 1 - w) on every active Weight Binding mesh that has it. */
internal fun CanvasEditor.invertVertexGroupImpl() {
    val targets = weightBindingMeshTargets().map { it.id }
    if (targets.isEmpty()) return
    if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
        commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation(
            io.github.psd2live.application.WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT,
            buildJsonObject {
                put("edit", buildJsonObject {
                    put("action", "invert")
                    put("targets", JsonArray(targets.map(::JsonPrimitive)))
                    put("source_kind", weightBindingSourceKind.apiName)
                    if (weightBindingSourceId != null) put("source_id", weightBindingSourceId!!) else put("source_id", JsonNull)
                    weightBindingInfluenceId?.let { put("influence_id", it) }
                    put("cross_layer_sync", weightSyncCrossLayer)
                })
            },
        ))
        return
    }
    commitWeightOperation(io.github.psd2live.application.WorkspaceDocumentOperation("vertex_group_paint", buildJsonObject { put("edit", buildJsonObject {
        put("action", "invert"); put("targets", JsonArray(targets.map(::JsonPrimitive))); put("kind", weightGroupKind.jsonName)
    }) }))
}

/** Removes the brushed group or influence from every active Weight Binding mesh that has it. */
internal fun CanvasEditor.deleteVertexGroupImpl() {
    val targets = weightBindingMeshTargets()
    if (targets.isEmpty()) return
    if (weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
        for (t in targets) {
            removeMeshInfluence(t.id, weightBindingInfluenceId, weightBindingSourceKind, weightBindingSourceId)
        }
        return
    }
    val commands = targets.mapNotNull { t -> paintedGroup(t.id)?.let { SceneCommandApplier.deleteVertexGroup(t.id, it.name) } }
    if (commands.isEmpty()) return
    gestureState = null
    commitBatch(commands)
}

internal fun CanvasEditor.accumulateGlueHits(from: Offset, to: Offset, viewport: CanvasViewport) {
    val pair = glueMeshPair() ?: return
    val radius = (radius * viewport.scale).toFloat()
    fun hits(drawableId: String): Set<Int> {
        val layerId = layerIdForDrawable(drawableId) ?: return emptySet()
        val item = target(model, layerId, null) ?: return emptySet()
        return screen(item.geometry.points, item, viewport).mapIndexedNotNull { index, point ->
            if (distanceToSegment(point, from, to) <= radius) index else null
        }.toSet()
    }
    glueStrokeA = glueStrokeA + hits(pair.first)
    glueStrokeB = glueStrokeB + hits(pair.second)
}

/**
 * World points where Create glue would weld the two outlines, from the same planner the reducer
 * runs. Each direction is planned against the current meshes, so the count is a close preview
 * rather than an exact one.
 */
internal fun CanvasEditor.gluePreviewPointsImpl() : List<Pair<Float, Float>> {
    val pair = glueMeshPair() ?: return emptyList()
    val geometry = evaluatedGeometry() ?: return emptyList()
    val key = "${pair.first}|${pair.second}|$glueDistance|${cachedGeometrySource?.hashCode()}|${cachedGeometryPose.hashCode()}|${model.glues.hashCode()}"
    if (key == gluePreviewKey) return gluePreviewCached
    val idA = io.github.psd2live.rig.model.DrawableId(pair.first)
    val idB = io.github.psd2live.rig.model.DrawableId(pair.second)
    val a = geometry.worldPositions[idA] ?: return emptyList()
    val b = geometry.worldPositions[idB] ?: return emptyList()
    val meshA = model.drawables.firstOrNull { it.id == idA }?.mesh ?: return emptyList()
    val meshB = model.drawables.firstOrNull { it.id == idB }?.mesh ?: return emptyList()
    val glue = model.glues.firstOrNull { (it.meshA == idA && it.meshB == idB) || (it.meshA == idB && it.meshB == idA) }
    val usedA = glue?.pairs?.mapTo(HashSet()) { if (glue.meshA == idA) it.indexA else it.indexB }.orEmpty()
    val usedB = glue?.pairs?.mapTo(HashSet()) { if (glue.meshA == idA) it.indexB else it.indexA }.orEmpty()
    val fromA = io.github.psd2live.core.planGlueWelds(
        a, glueOutline(pair.first) - usedA, b, meshB.indices, glueDistance, usedB,
    )
    val fromB = io.github.psd2live.core.planGlueWelds(
        b, glueOutline(pair.second) - usedB - fromA.mapNotNull { it.existing }.toSet(), a, meshA.indices,
        glueDistance, usedA + fromA.map { it.seed },
    )
    val points = (fromA + fromB).map { it.x to it.y }
    gluePreviewKey = key
    gluePreviewCached = points
    return points
}
