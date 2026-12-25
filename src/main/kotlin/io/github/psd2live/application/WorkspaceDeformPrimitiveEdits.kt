package io.github.psd2live.application

import io.github.psd2live.core.*
import io.github.psd2live.project.WorkspaceDocument
import io.github.psd2live.rig.edit.MeshTopology
import io.github.psd2live.rig.model.*
import kotlinx.serialization.json.*

/**
 * Neutral document edits and MCP operations for the unified deformation primitives:
 * - Multi-source [DeformInfluence] (`influence_put`, `influence_delete`)
 * - Shared [SurfaceSlice] (`surface_slice_put`, `surface_slice_delete`)
 * - Native [Bone] (`bone_put`, `bone_delete`)
 * - Unified Weight Binding painting (`weight_binding_paint`), supporting single-layer and
 *   Cross-Layer Sync (Seam Sync) spatial weight strokes across overlapping meshes in one atomic commit.
 */
internal object WorkspaceDeformPrimitiveEdits {
    const val OP_INFLUENCE_PUT = "influence_put"
    const val OP_INFLUENCE_DELETE = "influence_delete"
    const val OP_SURFACE_SLICE_PUT = "surface_slice_put"
    const val OP_SURFACE_SLICE_DELETE = "surface_slice_delete"
    const val OP_BONE_PUT = "bone_put"
    const val OP_BONE_DELETE = "bone_delete"
    const val OP_WEIGHT_BINDING_PAINT = "weight_binding_paint"

    val supported: Set<String> = setOf(
        OP_INFLUENCE_PUT,
        OP_INFLUENCE_DELETE,
        OP_SURFACE_SLICE_PUT,
        OP_SURFACE_SLICE_DELETE,
        OP_BONE_PUT,
        OP_BONE_DELETE,
        OP_WEIGHT_BINDING_PAINT,
    )

    fun apply(operation: WorkspaceDocumentOperation, document: WorkspaceDocument, model: RigPreviewModel): WorkspaceDocument {
        val puppet = model.rig.puppet
        if (operation.operation == OP_WEIGHT_BINDING_PAINT) {
            return applyWeightBindingPaint(operation, document, model)
        }
        val commands = commands(puppet, operation)
        if (commands.isEmpty()) return document
        return WorkspaceDocumentEdits.journal(document, model, commands)
    }

    fun commands(puppet: PuppetModel, operation: WorkspaceDocumentOperation): JsonArray {
        validateOperationSchema(operation.request, WorkspaceDeformPrimitiveSchemas.request(operation.operation))
        return when (operation.operation) {
            OP_INFLUENCE_PUT -> JsonArray(listOf(buildInfluencePut(puppet, operation.request)))
            OP_INFLUENCE_DELETE -> JsonArray(listOf(buildInfluenceDelete(puppet, operation.request)))
            OP_SURFACE_SLICE_PUT -> JsonArray(listOf(buildSurfaceSlicePut(puppet, operation.request)))
            OP_SURFACE_SLICE_DELETE -> JsonArray(listOf(buildSurfaceSliceDelete(puppet, operation.request)))
            OP_BONE_PUT -> JsonArray(listOf(buildBonePut(puppet, operation.request)))
            OP_BONE_DELETE -> JsonArray(listOf(buildBoneDelete(puppet, operation.request)))
            OP_WEIGHT_BINDING_PAINT -> buildWeightBindingCommands(puppet, operation.request.getValue("edit").jsonObject)
            else -> error("Unsupported deformation primitive operation: ${operation.operation}")
        }
    }

    private fun applyWeightBindingPaint(
        operation: WorkspaceDocumentOperation,
        document: WorkspaceDocument,
        model: RigPreviewModel,
    ): WorkspaceDocument {
        validateOperationSchema(operation.request, WorkspaceDeformPrimitiveSchemas.request(OP_WEIGHT_BINDING_PAINT))
        val edit = operation.request.getValue("edit").jsonObject
        val sourceKind = edit.getValue("source_kind").jsonPrimitive.content
        if (sourceKind == "simulation") {
            // Delegate cleanly to existing simulation vertex_group_paint path for full compatibility.
            val groupKind = edit["source_id"]?.jsonPrimitive?.contentOrNull
                ?: throw IllegalArgumentException("source_id is required for simulation weight painting (e.g. pin, stiffness, goal)")
            val delegatedEdit = buildJsonObject {
                put("targets", edit.getValue("targets"))
                put("kind", groupKind)
                edit["influence_id"]?.let { put("name", it) }
                put("action", edit.getValue("action"))
                for (key in listOf("pose", "mode", "strength", "value", "points", "point_batches", "radius", "hardness",
                    "shape", "angle", "aspect", "falloff", "connected_only", "from", "to")) {
                    edit[key]?.let { put(key, it) }
                }
            }
            val delegatedReq = buildJsonObject {
                put("edit", delegatedEdit)
                operation.request["auto_bake"]?.let { put("auto_bake", it) }
            }
            return WorkspaceCanvasWeightEdits.apply(
                WorkspaceDocumentOperation("vertex_group_paint", delegatedReq),
                document,
                model,
            )
        }
        val writes = buildWeightBindingCommands(model.rig.puppet, edit)
        if (writes.isEmpty()) return document
        return WorkspaceDocumentEdits.journal(document, model, writes)
    }

    private fun mesh(puppet: PuppetModel, raw: String): Drawable {
        val id = DrawableId(raw.removePrefix("mesh:"))
        return puppet.drawables.firstOrNull { it.id == id && it.mesh != null }
            ?: throw IllegalArgumentException("Mesh not found: $raw")
    }

    private fun pose(puppet: PuppetModel, request: JsonObject): Map<String, Float> {
        val result = request["pose"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.float }
        val parameters = puppet.parameters.associateBy { it.id.raw }
        require(result.all { (id, value) -> parameters[id]?.let { value.isFinite() && value in it.min..it.max } == true }) {
            "Pose contains an unknown or out-of-range parameter"
        }
        return result
    }

    private fun defaultBlendMode(sourceKind: String): String =
        if (sourceKind == "bone") "skin_dqs" else "weighted_sum"

    private fun deterministicInfluenceId(
        drawable: Drawable,
        sourceKind: String,
        sourceId: String?,
        requestedId: String?,
    ): String {
        if (!requestedId.isNullOrBlank()) return requestedId
        val targetSource = when (sourceKind) {
            "bone" -> InfluenceSource.Bone(BoneId(requireNotNull(sourceId) { "Bone influence requires source_id" }))
            "deformer_chain" -> InfluenceSource.DeformerChain(sourceId?.let(::DeformerId))
            else -> throw IllegalArgumentException("Unknown influence source_kind: $sourceKind")
        }
        drawable.influences.firstOrNull { it.source == targetSource }?.id?.let { return it }
        val existingIds = drawable.influences.mapNotNullTo(HashSet()) { it.id }
        val base = "Infl_${drawable.id.raw}_${sourceKind}_${sourceId ?: "root"}"
        if (base !in existingIds) return base
        return generateSequence(1) { it + 1 }.map { "${base}_$it" }.first { it !in existingIds }
    }

    private fun buildInfluencePut(puppet: PuppetModel, request: JsonObject): JsonObject {
        val meshIdRaw = request["mesh_id"]?.jsonPrimitive?.contentOrNull
            ?: request["target"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("mesh_id is required")
        val drawable = mesh(puppet, meshIdRaw)
        val sourceKind = request.getValue("source_kind").jsonPrimitive.content
        val sourceId = request["source_id"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
        if (sourceKind == "bone") {
            require(!sourceId.isNullOrBlank()) { "Bone influence requires source_id" }
        }
        val requestedBlendMode = request["blend_mode"]?.jsonPrimitive?.contentOrNull
        val weights = request.getValue("weights").jsonArray
        val vertexIndices = request["vertex_indices"]?.jsonArray
        val vertexCount = drawable.mesh!!.vertexCount
        if (vertexIndices == null || vertexIndices.isEmpty()) {
            require(weights.size == vertexCount) { "Dense weights length (${weights.size}) must match mesh vertex count ($vertexCount)" }
        } else {
            require(weights.size == vertexIndices.size) { "Sparse weights length (${weights.size}) must match vertex_indices length (${vertexIndices.size})" }
            require(vertexIndices.all { it.jsonPrimitive.int in 0 until vertexCount }) { "vertex_indices contains an out-of-range vertex index" }
        }
        val id = deterministicInfluenceId(drawable, sourceKind, sourceId, request["id"]?.jsonPrimitive?.contentOrNull)
        val hasExisting = drawable.influences.any { it.id == id }
        return buildJsonObject {
            put("op", OP_INFLUENCE_PUT)
            put("mesh_id", drawable.id.raw)
            put("id", id)
            put("source_kind", sourceKind)
            if (sourceId != null) put("source_id", sourceId) else put("source_id", JsonNull)
            if (requestedBlendMode != null) {
                put("blend_mode", requestedBlendMode)
            } else if (!hasExisting) {
                put("blend_mode", defaultBlendMode(sourceKind))
            }
            put("weights", weights)
            if (vertexIndices != null && vertexIndices.isNotEmpty()) put("vertex_indices", vertexIndices)
            val meshPositions = drawable.mesh!!.positions
            val fullNorm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(meshPositions)
            if ((vertexIndices == null || vertexIndices.isEmpty()) && fullNorm.size == weights.size * 2) {
                putJsonArray(MeshSpatialResampler.REST_POSITIONS_KEY) { fullNorm.forEach { add(MeshSpatialResampler.round4(it)) } }
            } else if (vertexIndices != null && vertexIndices.isNotEmpty()) {
                putJsonArray(MeshSpatialResampler.REST_POSITIONS_KEY) {
                    for (el in vertexIndices) {
                        val idx = el.jsonPrimitive.int
                        add(MeshSpatialResampler.round4(fullNorm[idx * 2]))
                        add(MeshSpatialResampler.round4(fullNorm[idx * 2 + 1]))
                    }
                }
            }
            request["intensity"]?.let { put("intensity", it) }
            request["intensity_channels"]?.let { put("intensity_channels", it) }
            request["group_id"]?.let { put("group_id", it) }
            request["order"]?.let { put("order", it) }
        }
    }

    private fun buildInfluenceDelete(puppet: PuppetModel, request: JsonObject): JsonObject {
        val meshIdRaw = request["mesh_id"]?.jsonPrimitive?.contentOrNull
            ?: request["target"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("mesh_id is required")
        val drawable = mesh(puppet, meshIdRaw)
        val id = request["id"]?.jsonPrimitive?.contentOrNull
        val sourceKind = request["source_kind"]?.jsonPrimitive?.contentOrNull
        val sourceId = request["source_id"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
        require(id != null || sourceKind != null) { "Provide id or source_kind to delete an influence" }
        return buildJsonObject {
            put("op", OP_INFLUENCE_DELETE)
            put("mesh_id", drawable.id.raw)
            if (id != null) put("id", id)
            if (sourceKind != null) put("source_kind", sourceKind)
            if ("source_id" in request) {
                if (sourceId != null) put("source_id", sourceId) else put("source_id", JsonNull)
            }
        }
    }

    private fun buildSurfaceSlicePut(puppet: PuppetModel, request: JsonObject): JsonObject {
        val host = mesh(puppet, request.getValue("mesh_id").jsonPrimitive.content)
        val existingIds = puppet.surfaceSlices.mapTo(HashSet()) { it.id.raw } + puppet.drawables.mapTo(HashSet()) { it.id.raw }
        val id = request["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: generateSequence(0) { it + 1 }.map { "Slice_${host.id.raw}_$it" }.first { it !in existingIds }
        val name = request["name"]?.jsonPrimitive?.contentOrNull ?: id
        val hostMesh = host.mesh!!
        val indices = request["indices"]?.jsonArray
        val rawIndices = if (indices != null) {
            require(indices.size % 3 == 0) { "Surface slice indices length must be a multiple of 3" }
            val vCount = hostMesh.vertexCount
            val parsed = IntArray(indices.size) { indices[it].jsonPrimitive.int }
            require(parsed.all { it in 0 until vCount }) { "Surface slice indices contain an out-of-range vertex index" }
            parsed
        } else null
        val triAnchors = rawIndices?.takeIf { it.isNotEmpty() }?.let {
            MeshSpatialResampler.captureSliceTriangleAnchors(it, hostMesh.positions)
        }
        val requestUvs = request["uvs"]?.jsonArray
        return buildJsonObject {
            put("op", OP_SURFACE_SLICE_PUT)
            put("id", id)
            put("name", name)
            put("mesh_id", host.id.raw)
            indices?.let { put("indices", it) }
            if (triAnchors != null && triAnchors.isNotEmpty()) {
                putJsonArray(MeshSpatialResampler.TRIANGLE_ANCHORS_KEY) { triAnchors.forEach { add(it) } }
            }
            requestUvs?.let {
                put("uvs", it)
                if (it.size == hostMesh.positions.size) {
                    val norm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(hostMesh.positions)
                    putJsonArray(MeshSpatialResampler.REST_POSITIONS_KEY) { norm.forEach { v -> add(MeshSpatialResampler.round4(v)) } }
                }
            }
            request["draw_order"]?.let { put("draw_order", it) }
            request["opacity"]?.let { put("opacity", it) }
            request["part_id"]?.let { put("part_id", it) }
            request["layer_id"]?.let { put("layer_id", it) }
            request["texture_source_id"]?.let { put("texture_source_id", it) }
        }
    }

    private fun buildSurfaceSliceDelete(puppet: PuppetModel, request: JsonObject): JsonObject {
        val id = request.getValue("id").jsonPrimitive.content
        require(puppet.surfaceSlices.any { it.id.raw == id }) { "Surface slice not found: $id" }
        return buildJsonObject {
            put("op", OP_SURFACE_SLICE_DELETE)
            put("id", id)
        }
    }

    private fun buildBonePut(puppet: PuppetModel, request: JsonObject): JsonObject {
        val existingIds = puppet.bones.mapTo(HashSet()) { it.id.raw }
        val id = request["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: generateSequence(0) { it + 1 }.map { "Bone_$it" }.first { it !in existingIds }
        val name = request["name"]?.jsonPrimitive?.contentOrNull ?: id
        val parent = request["parent"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
        if (parent != null) {
            require(parent != id) { "Bone cannot parent itself: $id" }
            val boneById = puppet.bones.associateBy { it.id.raw }
            val deformerById = puppet.deformers.associateBy { it.id.raw }
            require(parent in boneById || parent in deformerById) { "Bone parent not found: $parent" }
            var cur: String? = parent
            val visited = HashSet<String>()
            while (cur != null && visited.add(cur)) {
                require(cur != id) { "Bone parenting cycle detected involving $id and $parent" }
                cur = boneById[cur]?.parent ?: deformerById[cur]?.parent?.raw
            }
        }
        val minAngle = request["min_angle"]?.jsonPrimitive?.floatOrNull
        val maxAngle = request["max_angle"]?.jsonPrimitive?.floatOrNull
        if (minAngle != null && maxAngle != null) {
            require(minAngle.isFinite() && maxAngle.isFinite() && minAngle <= maxAngle) {
                "Bone min_angle ($minAngle) must be finite and <= max_angle ($maxAngle)"
            }
        }
        return buildJsonObject {
            put("op", OP_BONE_PUT)
            put("id", id)
            put("name", name)
            if (parent != null) put("parent", parent)
            request["part_id"]?.let { put("part_id", it) }
            put("rest_x", request.getValue("rest_x"))
            put("rest_y", request.getValue("rest_y"))
            put("rest_angle", request.getValue("rest_angle"))
            put("length", request.getValue("length"))
            request["parameter_id"]?.let { put("parameter_id", it) }
            request["min_angle"]?.let { put("min_angle", it) }
            request["max_angle"]?.let { put("max_angle", it) }
            request["direction"]?.let { put("direction", it) }
        }
    }

    private fun buildBoneDelete(puppet: PuppetModel, request: JsonObject): JsonObject {
        val id = request.getValue("id").jsonPrimitive.content
        require(puppet.bones.any { it.id.raw == id }) { "Bone not found: $id" }
        return buildJsonObject {
            put("op", OP_BONE_DELETE)
            put("id", id)
        }
    }

    /**
     * Resolves visible meshes whose bounding boxes overlap [primary] at rest/pose,
     * used by Cross-Layer Sync (Seam Sync) when auto-syncing overlapping layers.
     */
    fun findOverlappingMeshes(puppet: PuppetModel, primary: DrawableId, pose: Map<String, Float> = emptyMap()): List<DrawableId> {
        val visibleIds = puppet.visibleDrawableIds()
        val evaluated = RigDeformationEvaluator().evaluate(
            puppet,
            pose.mapKeys { ParameterId(it.key) },
        ).worldPositions
        val primaryPts = evaluated[primary] ?: return listOf(primary)
        val primaryBox = boundsOf(primaryPts) ?: return listOf(primary)
        val result = mutableListOf(primary)
        for (drawable in puppet.drawables) {
            if (drawable.id == primary || drawable.mesh == null || drawable.id !in visibleIds) continue
            val pts = evaluated[drawable.id] ?: continue
            val box = boundsOf(pts) ?: continue
            if (boxesOverlap(primaryBox, box)) {
                result += drawable.id
            }
        }
        return result
    }

    private fun boundsOf(pts: FloatArray): FloatArray? {
        if (pts.size < 2) return null
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (i in pts.indices step 2) {
            val x = pts[i]
            val y = pts[i + 1]
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    private fun boxesOverlap(a: FloatArray, b: FloatArray): Boolean =
        a[0] <= b[2] && a[2] >= b[0] && a[1] <= b[3] && a[3] >= b[1]

    private fun buildWeightBindingCommands(puppet: PuppetModel, edit: JsonObject): JsonArray {
        val explicitTargets = edit.getValue("targets").jsonArray.map { mesh(puppet, it.jsonPrimitive.content).id }
        require(explicitTargets.distinct().size == explicitTargets.size) { "Weight binding targets must be unique" }
        val sourceKind = edit.getValue("source_kind").jsonPrimitive.content
        val sourceId = edit["source_id"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }
        if (sourceKind == "bone") {
            require(!sourceId.isNullOrBlank()) { "Bone weight binding requires source_id" }
        }
        val requestedBlendMode = edit["blend_mode"]?.jsonPrimitive?.contentOrNull
        val requestedIntensity = edit["intensity"]?.jsonPrimitive?.floatOrNull
        val requestedInfluenceId = edit["influence_id"]?.jsonPrimitive?.contentOrNull
        val groupId = edit["group_id"]?.jsonPrimitive?.contentOrNull
        val action = edit.getValue("action").jsonPrimitive.content
        val pose = pose(puppet, edit)
        val crossLayerSync = edit["cross_layer_sync"]?.jsonPrimitive?.booleanOrNull ?: false
        val syncOverlapping = edit["sync_overlapping"]?.jsonPrimitive?.booleanOrNull ?: false
        val targets = if (crossLayerSync && syncOverlapping && explicitTargets.size == 1) {
            findOverlappingMeshes(puppet, explicitTargets.first(), pose)
        } else {
            explicitTargets
        }
        val connected = edit["connected_only"]?.jsonPrimitive?.booleanOrNull ?: false
        val surfaces = CanvasWeightAuthoring.surfaces(puppet, targets, pose, connected)
        val reaches = surfaces.map { FloatArray(it.points.size) }

        fun point(value: JsonElement): CanvasBrushPoint {
            val numbers = value.jsonArray.map { it.jsonPrimitive.float }
            require(numbers.size == 2 && numbers.all(Float::isFinite)) { "Point must be [x, y]" }
            return CanvasBrushPoint(numbers[0], numbers[1])
        }

        when (action) {
            "brush" -> {
                val tip = CanvasBrushTip(
                    edit.getValue("radius").jsonPrimitive.float,
                    edit["hardness"]?.jsonPrimitive?.floatOrNull ?: 0.5f,
                    edit["shape"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let(CanvasBrushShape::valueOf) ?: CanvasBrushShape.CIRCLE,
                    edit["angle"]?.jsonPrimitive?.floatOrNull ?: 0f,
                    edit["aspect"]?.jsonPrimitive?.floatOrNull ?: 1f,
                    edit["falloff"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let(CanvasBrushFalloff::valueOf) ?: CanvasBrushFalloff.SMOOTH,
                )
                require(tip.angleDeg.isFinite()) { "Brush angle must be finite" }
                val segments = CanvasWeightStroke.segments(edit)
                for ((from, to) in segments) {
                    canvasWeightCheckpoint()
                    val current = canvasBrushWeights(surfaces, from, to, tip, connected)
                    for (at in reaches.indices) {
                        for (i in reaches[at].indices) {
                            if (i % 512 == 0) canvasWeightCheckpoint()
                            reaches[at][i] = maxOf(reaches[at][i], current[at][i])
                        }
                    }
                }
            }
            "gradient" -> {
                val from = point(edit.getValue("from"))
                val to = point(edit.getValue("to"))
                for (at in surfaces.indices) {
                    CanvasWeightAuthoring.gradient(surfaces[at].points, from, to).copyInto(reaches[at])
                }
            }
            "fill", "clear" -> {
                val fillVal = if (action == "clear") 0f else (edit["value"]?.jsonPrimitive?.floatOrNull ?: 1f).coerceIn(0f, 1f)
                for (at in reaches.indices) reaches[at].fill(fillVal)
            }
            "invert" -> Unit
            else -> throw IllegalArgumentException("Unsupported weight binding action: $action")
        }

        val mode = edit["mode"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let(CanvasWeightAuthoring.Mode::valueOf)
            ?: CanvasWeightAuthoring.Mode.ADD
        val strength = edit["strength"]?.jsonPrimitive?.floatOrNull ?: 1f

        val targetSource = when (sourceKind) {
            "bone" -> InfluenceSource.Bone(BoneId(sourceId!!))
            "deformer_chain" -> InfluenceSource.DeformerChain(sourceId?.let(::DeformerId))
            else -> throw IllegalArgumentException("Unsupported source_kind: $sourceKind")
        }

        return buildJsonArray {
            for ((at, id) in targets.withIndex()) {
                canvasWeightCheckpoint()
                val drawable = puppet.drawables.first { it.id == id }
                val meshObj = drawable.mesh ?: continue
                val vertexCount = meshObj.vertexCount
                val existing = if (requestedInfluenceId != null) {
                    drawable.influences.firstOrNull { it.id == requestedInfluenceId }
                } else {
                    drawable.influences.firstOrNull { it.source == targetSource }
                }
                if (action == "invert" && existing == null) continue
                val base = existingDenseWeights(existing, vertexCount)
                val updated = when (action) {
                    "invert" -> CanvasWeightAuthoring.invert(base)
                    "fill", "clear" -> reaches[at]
                    else -> CanvasWeightAuthoring.apply(
                        base,
                        reaches[at],
                        mode,
                        strength,
                        if (mode == CanvasWeightAuthoring.Mode.SMOOTH) MeshTopology.buildVertexAdjacency(vertexCount, meshObj.indices) else null,
                    )
                }
                if (existing == null && updated.none { it > 0f }) continue
                val inflId = deterministicInfluenceId(drawable, sourceKind, sourceId, requestedInfluenceId ?: existing?.id)
                val normPositions = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(meshObj.positions)
                add(buildJsonObject {
                    put("op", OP_INFLUENCE_PUT)
                    put("mesh_id", id.raw)
                    put("id", inflId)
                    put("source_kind", sourceKind)
                    if (sourceId != null) put("source_id", sourceId) else put("source_id", JsonNull)
                    put("blend_mode", requestedBlendMode ?: existing?.blendMode?.name?.lowercase() ?: defaultBlendMode(sourceKind))
                    put("weights", JsonArray(updated.map(::JsonPrimitive)))
                    putJsonArray(MeshSpatialResampler.REST_POSITIONS_KEY) { normPositions.forEach { add(MeshSpatialResampler.round4(it)) } }
                    put("intensity", requestedIntensity ?: existing?.intensity ?: 1f)
                    val effectiveGroupId = groupId ?: existing?.groupId
                        ?: if (crossLayerSync) "sync_${sourceKind}_${sourceId ?: "root"}" else null
                    if (effectiveGroupId != null) put("group_id", effectiveGroupId)
                    existing?.order?.let { put("order", it) }
                })
            }
        }
    }

    internal fun existingDenseWeights(influence: DeformInfluence?, vertexCount: Int): FloatArray {
        val out = FloatArray(vertexCount)
        if (influence == null) return out
        if (influence.vertexIndices.isEmpty()) {
            val len = minOf(vertexCount, influence.weights.size)
            for (i in 0 until len) out[i] = influence.weights[i]
        } else {
            val len = minOf(influence.vertexIndices.size, influence.weights.size)
            for (i in 0 until len) {
                val idx = influence.vertexIndices[i]
                if (idx in 0 until vertexCount) out[idx] = influence.weights[i]
            }
        }
        return out
    }
}

internal object WorkspaceDeformPrimitiveSchemas {
    private fun text() = buildJsonObject { put("type", "string"); put("minLength", 1) }
    private fun nullableText() = buildJsonObject {
        putJsonArray("type") { add("string"); add("null") }
    }
    private fun number(min: Float? = null, max: Float? = null) = buildJsonObject {
        put("type", "number"); min?.let { put("minimum", it) }; max?.let { put("maximum", it) }
    }
    private fun integer(min: Int? = null, max: Int? = null) = buildJsonObject {
        put("type", "integer"); min?.let { put("minimum", it) }; max?.let { put("maximum", it) }
    }
    private fun boolean() = buildJsonObject { put("type", "boolean") }
    private fun choice(vararg values: String) = buildJsonObject {
        put("type", "string"); put("enum", JsonArray(values.map(::JsonPrimitive)))
    }
    private fun array(item: JsonObject, min: Int = 0, max: Int = 65536) = buildJsonObject {
        put("type", "array"); put("items", item); put("minItems", min); put("maxItems", max)
    }
    private fun obj(fields: Map<String, JsonObject>, required: List<String>) = buildJsonObject {
        put("type", "object"); put("additionalProperties", false)
        put("properties", JsonObject(fields))
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }

    private val point = array(number(), 2, 2)
    private val pose = buildJsonObject { put("type", "object"); put("additionalProperties", number()) }
    private val intensityChannel = obj(
        mapOf(
            "parameter" to text(),
            "keys" to array(number(), 1, 256),
            "values" to array(number(), 1, 256),
        ),
        listOf("parameter", "keys", "values"),
    )

    val influencePut = obj(
        mapOf(
            "mesh_id" to text(),
            "target" to text(),
            "id" to text(),
            "source_kind" to choice("bone", "deformer_chain"),
            "source_id" to nullableText(),
            "blend_mode" to choice("weighted_sum", "skin_lbs", "skin_dqs"),
            "weights" to array(number(-10f, 10f), 1, 65536),
            "vertex_indices" to array(integer(0), 0, 65536),
            "intensity" to number(0f, 1f),
            "intensity_channels" to array(intensityChannel, 0, 32),
            "group_id" to text(),
            "order" to integer(),
        ),
        listOf("source_kind", "weights"),
    )

    val influenceDelete = obj(
        mapOf(
            "mesh_id" to text(),
            "target" to text(),
            "id" to text(),
            "source_kind" to choice("bone", "deformer_chain"),
            "source_id" to nullableText(),
        ),
        emptyList(),
    )

    val surfaceSlicePut = obj(
        mapOf(
            "id" to text(),
            "name" to text(),
            "mesh_id" to text(),
            "indices" to array(integer(0), 0, 196608),
            "uvs" to array(number(), 0, 131072),
            "draw_order" to number(0f, 1000f),
            "opacity" to number(0f, 1f),
            "part_id" to text(),
            "layer_id" to text(),
            "texture_source_id" to text(),
        ),
        listOf("mesh_id"),
    )

    val surfaceSliceDelete = obj(
        mapOf("id" to text()),
        listOf("id"),
    )

    val bonePut = obj(
        mapOf(
            "id" to text(),
            "name" to text(),
            "parent" to nullableText(),
            "part_id" to text(),
            "rest_x" to number(),
            "rest_y" to number(),
            "rest_angle" to number(),
            "length" to number(0f, 100000f),
            "parameter_id" to text(),
            "min_angle" to number(-360f, 360f),
            "max_angle" to number(-360f, 360f),
            "direction" to number(-1f, 1f),
        ),
        listOf("rest_x", "rest_y", "rest_angle", "length"),
    )

    val boneDelete = obj(
        mapOf("id" to text()),
        listOf("id"),
    )

    private val weightBindingCommon = mapOf(
        "targets" to array(text(), 1, 64),
        "source_kind" to choice("bone", "deformer_chain", "simulation"),
        "source_id" to nullableText(),
        "influence_id" to text(),
        "blend_mode" to choice("weighted_sum", "skin_lbs", "skin_dqs"),
        "intensity" to number(0f, 1f),
        "group_id" to text(),
        "cross_layer_sync" to boolean(),
        "sync_overlapping" to boolean(),
        "pose" to pose,
        "mode" to choice("add", "subtract", "set", "smooth"),
        "strength" to number(0f, 1f),
    )

    private val weightBindingBrushFields = mapOf(
        "points" to array(point, 1, CanvasWeightStroke.POINTS_PER_BATCH),
        "point_batches" to array(array(point, 1, CanvasWeightStroke.POINTS_PER_BATCH), 1, CanvasWeightStroke.MAX_BATCHES),
        "radius" to number(0.5f, 4096f),
        "hardness" to number(0f, 0.95f),
        "shape" to choice("circle", "line", "rectangle"),
        "angle" to number(),
        "aspect" to number(0.1f, 10f),
        "falloff" to choice("smooth", "sphere", "root", "inverse_square", "sharp", "linear", "constant", "random"),
        "connected_only" to boolean(),
    )

    private fun wbVariant(action: String, fields: Map<String, JsonObject>, required: List<String>) = obj(
        weightBindingCommon + fields + ("action" to buildJsonObject { put("type", "string"); put("const", action) }),
        listOf("action", "targets", "source_kind") + required,
    )

    val weightBindingEdit = buildJsonObject {
        put("type", "object")
        put("additionalProperties", false)
        put("properties", JsonObject(weightBindingCommon + weightBindingBrushFields + mapOf(
            "from" to point,
            "to" to point,
            "value" to number(0f, 1f),
            "action" to choice("brush", "gradient", "invert", "fill", "clear"),
        )))
        put("required", JsonArray(listOf("action", "targets", "source_kind").map(::JsonPrimitive)))
        put("oneOf", JsonArray(listOf(
            wbVariant("brush", weightBindingBrushFields - "point_batches", listOf("points", "radius")),
            wbVariant("brush", weightBindingBrushFields - "points", listOf("point_batches", "radius")),
            wbVariant("gradient", mapOf("from" to point, "to" to point), listOf("from", "to")),
            wbVariant("invert", emptyMap(), emptyList()),
            wbVariant("fill", mapOf("value" to number(0f, 1f)), emptyList()),
            wbVariant("clear", emptyMap(), emptyList()),
        )))
    }

    val weightBindingPaint = obj(
        mapOf("edit" to weightBindingEdit, "auto_bake" to boolean()),
        listOf("edit"),
    )

    fun request(id: String): JsonObject = when (id) {
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_PUT -> influencePut
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_DELETE -> influenceDelete
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT -> surfaceSlicePut
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_DELETE -> surfaceSliceDelete
        WorkspaceDeformPrimitiveEdits.OP_BONE_PUT -> bonePut
        WorkspaceDeformPrimitiveEdits.OP_BONE_DELETE -> boneDelete
        WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT -> weightBindingPaint
        else -> error("Unknown deformation primitive operation: $id")
    }
}

/** Register neutral MCP/application operations for native Bones, DeformInfluences, SurfaceSlices, and unified Weight Binding. */
internal fun registerDeformPrimitiveOperations(registry: WorkspaceOperationRegistry, port: WorkspaceDocumentPort) {
    val s = WorkspaceResultSchema
    val output = s.obj(
        s.identity + mapOf("applied" to s.constant(false), "changed" to s.array(s.handle(), 1, Int.MAX_VALUE)),
        s.identity.keys,
    )
    val descriptions = mapOf(
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_PUT to
            "Create or update a per-mesh DeformInfluence binding a Bone or DeformerChain source with 0..1 vertex weights, blend mode (weighted_sum, skin_lbs, skin_dqs), and optional parameter-driven intensity channels.",
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_DELETE to
            "Remove a DeformInfluence from a mesh by influence id or source_kind/source_id.",
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT to
            "Create or update a shared SurfaceSlice that reuses a host mesh's deformed vertex buffer with its own triangle indices, draw order, opacity, and texture binding.",
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_DELETE to
            "Delete a SurfaceSlice by id.",
        WorkspaceDeformPrimitiveEdits.OP_BONE_PUT to
            "Create or update a first-class native Bone in the transform hierarchy (parented to a deformer, another bone, or canvas root) with real-time evaluation.",
        WorkspaceDeformPrimitiveEdits.OP_BONE_DELETE to
            "Delete a native Bone by id.",
        WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT to
            "Unified Weight Binding brush/gradient/fill/clear/invert for Bone influences, DeformerChain influences, or simulation vertex groups. Set cross_layer_sync=true to paint the exact same spatial weight field across multiple overlapping meshes in one atomic stroke.",
    )
    val summaries = mapOf(
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_PUT to "Updated mesh deform influence",
        WorkspaceDeformPrimitiveEdits.OP_INFLUENCE_DELETE to "Deleted mesh deform influence",
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_PUT to "Updated surface slice",
        WorkspaceDeformPrimitiveEdits.OP_SURFACE_SLICE_DELETE to "Deleted surface slice",
        WorkspaceDeformPrimitiveEdits.OP_BONE_PUT to "Updated native bone",
        WorkspaceDeformPrimitiveEdits.OP_BONE_DELETE to "Deleted native bone",
        WorkspaceDeformPrimitiveEdits.OP_WEIGHT_BINDING_PAINT to "Painted unified binding weights",
    )
    for (id in WorkspaceDeformPrimitiveEdits.supported) {
        val business = WorkspaceDeformPrimitiveSchemas.request(id)
        val properties = business.getValue("properties").jsonObject + ("state" to s.handle())
        val schema = JsonObject(
            business + mapOf(
                "properties" to JsonObject(properties),
                "required" to JsonArray(listOf(JsonPrimitive("state")) + business.getValue("required").jsonArray),
            ),
        )
        registry.register(
            WorkspaceOperationDefinition(
                id = id,
                description = descriptions.getValue(id),
                requestSchema = schema,
                kind = WorkspaceOperationKind.DOCUMENT,
                batchable = true,
                resultSchema = output,
            ),
        ) { request, context ->
            val operation = WorkspaceDocumentOperation(id, JsonObject(request - "state"))
            validateOperationSchema(operation.request, business)
            WorkspaceOperationOutput(
                port.applyDocumentEdits(
                    request.getValue("state").jsonPrimitive.content,
                    summaries.getValue(id),
                    listOf(operation),
                    context.author,
                ).compact(),
            )
        }
    }
}
