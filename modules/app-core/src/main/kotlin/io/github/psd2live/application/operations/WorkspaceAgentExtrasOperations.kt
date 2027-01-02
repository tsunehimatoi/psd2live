/** Registers agent-facing batch query, spatial hit-test, pre-export audit, and CPU motion-capture operations. */
package io.github.psd2live.application

import io.github.psd2live.core.MotionClips
import io.github.psd2live.core.RigCanvasSupport
import io.github.psd2live.core.quality.GeneratedOverrideQuality
import io.github.psd2live.core.quality.RegenerationQuality
import io.github.psd2live.core.quality.SkeletonBindingQuality
import io.github.psd2live.document.Bounds
import io.github.psd2live.project.WorkspaceViewBackground
import io.github.psd2live.project.WorkspaceViewFrame
import io.github.psd2live.rig.model.ChannelGrids
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.ParameterId
import io.github.psd2live.rig.model.PuppetModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Agent-focused read-only inspection, spatial query, pre-export audit, and pure-CPU motion capture operations.
 * Exposed via [registerAgentExtrasOperations] so [WorkspaceOperations] can wire them into the shared registry.
 */
fun registerAgentExtrasOperations(
    registry: WorkspaceOperationRegistry,
    workspace: WorkspaceBackend,
    jobs: WorkspaceJobs,
    captureDirectory: Path = WorkspaceViewCaptureSandbox.defaultCaptureDirectory(),
) {
    val s = WorkspaceResultSchema
    val inspectRequestSchema = runCatching { registry.definition("workspace_inspect").requestSchema }.getOrElse {
        WorkspaceAgentExtrasSchemas.fallbackInspectRequest
    }
    val motionSampleRequestSchema = runCatching { registry.definition("motion_sample").requestSchema }.getOrElse {
        WorkspaceAgentExtrasSchemas.fallbackMotionSampleRequest
    }
    val queryBatchRequest = WorkspaceAgentExtrasSchemas.queryBatchRequest(
        inspectRequestSchema,
        motionSampleRequestSchema,
        WorkspaceMeshTopology.request,
    )

    registry.register(
        WorkspaceOperationDefinition(
            id = "workspace_query_batch",
            description = "Execute 1..32 read-only workspace_inspect, motion_sample, or mesh_get_topology queries on one captured workspace snapshot in a single call. Avoids N round-trips and guarantees snapshot consistency across all results.",
            requestSchema = queryBatchRequest,
            kind = WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceAgentExtrasSchemas.queryBatchResult,
        ),
    ) { request, _ ->
        val queries = workspace.captureQueries()
        val snapshot = queries.snapshot()
        val continueOnError = request.optBool("continue_on_error")
        val items = request.reqArray("queries")
        val results = items.mapIndexed { index, raw ->
            val item = raw.jsonObject
            val op = item.reqString("operation")
            val req = item.reqObject("request")
            val id = item.optString("id")
            try {
                val data = when (op) {
                    "workspace_inspect" -> queries.inspect(req)
                    "motion_sample" -> sampleMotionOnSnapshot(queries, req)
                    "mesh_get_topology" -> WorkspaceMeshTopology.read(queries, req)
                    else -> throw IllegalArgumentException("Unsupported query batch operation: $op")
                }
                buildJsonObject {
                    put("index", index)
                    id?.let { put("id", it) }
                    put("operation", op)
                    put("ok", true)
                    put("data", data)
                }
            } catch (e: Exception) {
                if (!continueOnError) throw e
                buildJsonObject {
                    put("index", index)
                    id?.let { put("id", it) }
                    put("operation", op)
                    put("ok", false)
                    put("error", e.message ?: e::class.simpleName ?: "Query failed")
                }
            }
        }
        WorkspaceOperationOutput(
            buildJsonObject {
                put("project_id", snapshot.projectId?.let(::JsonPrimitive) ?: JsonNull)
                put("state", snapshot.state)
                snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
                put("results", JsonArray(results))
            },
        )
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "workspace_spatial_query",
            description = "Hit-test a canvas point [x, y] or rectangle [left, top, right, bottom] at an optional parameter pose, returning matching layers, meshes, and deformers in front-to-back draw order with evaluated canvas bounds.",
            requestSchema = WorkspaceAgentExtrasSchemas.spatialQueryRequest,
            kind = WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceAgentExtrasSchemas.spatialQueryResult,
        ),
    ) { request, _ ->
        val queries = workspace.captureQueries()
        val result = runInterruptible(Dispatchers.Default) {
            executeSpatialQuery(queries, request)
        }
        WorkspaceOperationOutput(result)
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "workspace_audit",
            description = "Run a read-only pre-export model audit reporting degenerate/inverted triangles at rest and keyforms, unbound parameters, physics saturation or inactive groups, and override/regeneration/skeleton quality reports.",
            requestSchema = WorkspaceAgentExtrasSchemas.auditRequest,
            kind = WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceAgentExtrasSchemas.auditResult,
        ),
    ) { request, _ ->
        val queries = workspace.captureQueries()
        val result = runInterruptible(Dispatchers.Default) {
            executeWorkspaceAudit(queries, request)
        }
        WorkspaceOperationOutput(result)
    }

    registry.register(
        WorkspaceOperationDefinition(
            id = "view_render_motion",
            description = "Pure-CPU offscreen motion capture requiring no native Cubism Core. Renders a project motion clip_id or inline sweep keyframes across [start, end] at fps into contact_sheet, frames, gif, or apng inside WorkspaceViewCaptureSandbox, returning file paths and sampled parameter telemetry.",
            requestSchema = WorkspaceAgentExtrasSchemas.renderMotionRequest,
            kind = WorkspaceOperationKind.QUERY,
            resultSchema = WorkspaceAgentExtrasSchemas.renderMotionResult,
        ),
    ) { request, _ ->
        val queries = workspace.captureQueries()
        val sandboxDir = currentCoroutineContext()[WorkspaceSessionView]?.captureDirectory ?: captureDirectory
        val result = runInterruptible(Dispatchers.Default) {
            executeRenderMotion(queries, request, sandboxDir)
        }
        WorkspaceOperationOutput(result)
    }
    // Keep parameter referenced for future job-backed expansion while matching the requested signature.
    @Suppress("UNUSED_EXPRESSION")
    jobs
}

private fun sampleMotionOnSnapshot(queries: WorkspaceQueries, input: JsonObject): JsonObject {
    val id = input.reqString("id")
    val clip = queries.motionClips().firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Motion not found: $id")
    val time = input.reqDouble("time")
    val loop = input.optBool("loop", default = clip.loop)
    return buildJsonObject {
        put("state", queries.snapshot().state)
        put("id", id)
        put("time", time)
        putJsonObject("values") {
            MotionClips.sampleAll(clip, time, loop).forEach { (parameter, value) ->
                put(parameter.raw, value)
            }
        }
    }
}

private fun executeSpatialQuery(queries: WorkspaceQueries, request: JsonObject): JsonObject {
    val pointArray = request.optArray("point")
    val rectArray = request.optArray("rect")
    require((pointArray != null) xor (rectArray != null)) { "Provide exactly one of point [x, y] or rect [left, top, right, bottom]" }

    val snapshot = queries.snapshot()
    val model = requireNotNull(queries.hitAreaModel()) { "No workspace is loaded" }
    val puppet = model.rig.puppet

    val parameters = request.optObject("parameters")?.mapValues { (_, v) -> v.jsonPrimitive.float }.orEmpty()
    parameters.values.forEach { require(it.isFinite()) { "Parameter values must be finite" } }
    val includeHidden = request.optBool("include_hidden")
    val includeDeformers = request.optBool("include_deformers", default = true)

    val typedParameters = parameters.mapKeys { ParameterId(it.key) }
    val geometry = RigCanvasSupport.evaluateExact(model, typedParameters)
    val drawableBounds = RigCanvasSupport.boundsByDrawable(geometry)
    val deformerBounds = RigCanvasSupport.boundsByDeformer(model, drawableBounds)
    val visibleLayerIds = snapshot.layers.filter { it.visible && !it.deleted }.mapTo(HashSet()) { it.id }
    val layerSnapshotsById = snapshot.layers.associateBy { it.id }

    val mode: String
    val queryCoords: List<Float>
    val px: Float
    val py: Float
    val rLeft: Float
    val rTop: Float
    val rRight: Float
    val rBottom: Float
    if (pointArray != null) {
        mode = "point"
        px = pointArray[0].jsonPrimitive.float
        py = pointArray[1].jsonPrimitive.float
        require(px.isFinite() && py.isFinite()) { "point coordinates must be finite" }
        rLeft = px; rTop = py; rRight = px; rBottom = py
        queryCoords = listOf(px, py)
    } else {
        mode = "rect"
        rLeft = rectArray!![0].jsonPrimitive.float
        rTop = rectArray[1].jsonPrimitive.float
        rRight = rectArray[2].jsonPrimitive.float
        rBottom = rectArray[3].jsonPrimitive.float
        require(listOf(rLeft, rTop, rRight, rBottom).all(Float::isFinite) && rLeft <= rRight && rTop <= rBottom) {
            "rect must be finite [left, top, right, bottom] with left <= right and top <= bottom"
        }
        px = (rLeft + rRight) * 0.5f
        py = (rTop + rBottom) * 0.5f
        queryCoords = listOf(rLeft, rTop, rRight, rBottom)
    }

    val places = RigCanvasSupport.paintOrder(puppet, geometry.partDrawOrders) { RigCanvasSupport.displayOrder(model, it, geometry) }
        .withIndex().associate { (place, id) -> id.raw to place }
    val matchedDrawables = puppet.drawables.mapNotNull { drawable ->
        val bounds = drawableBounds[drawable.id.raw] ?: return@mapNotNull null
        val textureLayerId = model.rig.layerIdByDrawableId[drawable.id.raw]
        val ownLayerId = model.rig.ownLayerIdByDrawableId[drawable.id.raw] ?: textureLayerId
        val isVisible = drawable.isVisible && (textureLayerId == null || textureLayerId in visibleLayerIds)
        if (!includeHidden && !isVisible) return@mapNotNull null

        val hit = if (mode == "point") {
            if (px !in bounds.left..bounds.right || py !in bounds.top..bounds.bottom) {
                false
            } else {
                val mesh = drawable.mesh
                val positions = geometry.worldPositions[drawable.id]
                if (mesh != null && positions != null && mesh.indices.isNotEmpty()) {
                    pointHitsMesh(px, py, positions, mesh.indices)
                } else {
                    true
                }
            }
        } else {
            val aabbOverlap = bounds.right >= rLeft && bounds.left <= rRight && bounds.bottom >= rTop && bounds.top <= rBottom
            if (!aabbOverlap) {
                false
            } else {
                val mesh = drawable.mesh
                val positions = geometry.worldPositions[drawable.id]
                if (mesh != null && positions != null && mesh.indices.isNotEmpty()) {
                    rectHitsMesh(rLeft, rTop, rRight, rBottom, positions, mesh.indices)
                } else {
                    true
                }
            }
        }
        if (!hit) return@mapNotNull null

        val drawOrder = RigCanvasSupport.displayOrder(model, drawable, geometry)
        val opacity = geometry.opacity[drawable.id] ?: drawable.opacity
        SpatialMeshHit(
            drawableId = drawable.id.raw,
            name = drawable.name,
            layerId = ownLayerId,
            layerName = ownLayerId?.let { layerSnapshotsById[it]?.sourceName } ?: drawable.name,
            drawOrder = drawOrder,
            opacity = opacity,
            visible = isVisible,
            bounds = bounds,
            parentDeformerId = drawable.parentDeformerId?.raw,
        )
    }.sortedByDescending { places[it.drawableId] ?: -1 }

    val seenLayers = LinkedHashSet<String>()
    val layerHits = matchedDrawables.mapNotNull { hit ->
        val lid = hit.layerId ?: return@mapNotNull null
        if (!seenLayers.add(lid)) return@mapNotNull null
        buildJsonObject {
            put("layer_id", lid)
            put("name", hit.layerName)
            put("target", "mesh:${hit.drawableId}")
            put("draw_order", hit.drawOrder)
            put("opacity", hit.opacity)
            put("visible", hit.visible)
            putJsonArray("bounds") {
                add(JsonPrimitive(hit.bounds.left)); add(JsonPrimitive(hit.bounds.top))
                add(JsonPrimitive(hit.bounds.right)); add(JsonPrimitive(hit.bounds.bottom))
            }
            hit.parentDeformerId?.let { put("parent_deformer_id", it) }
        }
    }

    val meshHits = matchedDrawables.map { hit ->
        buildJsonObject {
            put("target", "mesh:${hit.drawableId}")
            put("id", hit.drawableId)
            put("name", hit.name)
            hit.layerId?.let { put("layer_id", it) }
            put("draw_order", hit.drawOrder)
            put("opacity", hit.opacity)
            put("visible", hit.visible)
            putJsonArray("bounds") {
                add(JsonPrimitive(hit.bounds.left)); add(JsonPrimitive(hit.bounds.top))
                add(JsonPrimitive(hit.bounds.right)); add(JsonPrimitive(hit.bounds.bottom))
            }
            hit.parentDeformerId?.let { put("parent_deformer_id", it) }
        }
    }

    val deformerById = puppet.deformers.associateBy { it.id }
    fun deformerDepth(deformer: Deformer): Int {
        var depth = 0
        var p = deformer.parent
        val seen = HashSet<String>()
        while (p != null && seen.add(p.raw)) {
            depth++
            p = deformerById[p]?.parent
        }
        return depth
    }

    val deformerHits = if (!includeDeformers) emptyList() else {
        puppet.deformers.mapNotNull { deformer ->
            // One its file hides is found too: the canvas picks it, and the meshes below it are drawn.
            val b = deformerBounds[deformer.id.raw] ?: return@mapNotNull null
            val overlaps = if (mode == "point") {
                px in b.left..b.right && py in b.top..b.bottom
            } else {
                b.right >= rLeft && b.left <= rRight && b.bottom >= rTop && b.top <= rBottom
            }
            if (!overlaps) return@mapNotNull null
            Triple(deformer, b, deformerDepth(deformer))
        }.sortedWith(compareByDescending<Triple<Deformer, Bounds, Int>> { it.third }.thenBy { it.first.id.raw })
            .map { (deformer, b, _) ->
                val kind = when (deformer) {
                    is Deformer.Warp -> "warp"
                    is Deformer.Rotation -> "rotation"
                }
                buildJsonObject {
                    put("target", "$kind:${deformer.id.raw}")
                    put("id", deformer.id.raw)
                    put("kind", kind)
                    put("name", deformer.name)
                    deformer.parent?.let { put("parent_id", it.raw) }
                    putJsonArray("bounds") {
                        add(JsonPrimitive(b.left)); add(JsonPrimitive(b.top))
                        add(JsonPrimitive(b.right)); add(JsonPrimitive(b.bottom))
                    }
                }
            }
    }

    return buildJsonObject {
        put("project_id", requireNotNull(snapshot.projectId))
        put("state", snapshot.state)
        snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
        put("mode", mode)
        putJsonArray("query") { queryCoords.forEach { add(JsonPrimitive(it)) } }
        putJsonObject("parameters") { parameters.toSortedMap().forEach { (k, v) -> put(k, v) } }
        put("layers", JsonArray(layerHits))
        put("meshes", JsonArray(meshHits))
        put("deformers", JsonArray(deformerHits))
    }
}

private data class SpatialMeshHit(
    val drawableId: String,
    val name: String,
    val layerId: String?,
    val layerName: String,
    val drawOrder: Float,
    val opacity: Float,
    val visible: Boolean,
    val bounds: Bounds,
    val parentDeformerId: String?,
)

private fun pointHitsMesh(canvasX: Float, canvasY: Float, positions: FloatArray, indices: IntArray): Boolean {
    for (offset in indices.indices step 3) {
        val a = indices[offset]; val b = indices[offset + 1]; val c = indices[offset + 2]
        if (a * 2 + 1 >= positions.size || b * 2 + 1 >= positions.size || c * 2 + 1 >= positions.size) continue
        val x0 = positions[a * 2]; val y0 = -positions[a * 2 + 1]
        val x1 = positions[b * 2]; val y1 = -positions[b * 2 + 1]
        val x2 = positions[c * 2]; val y2 = -positions[c * 2 + 1]
        if (pointInTriangle(canvasX, canvasY, x0, y0, x1, y1, x2, y2)) return true
    }
    return false
}

private fun rectHitsMesh(left: Float, top: Float, right: Float, bottom: Float, positions: FloatArray, indices: IntArray): Boolean {
    // Fast check: any vertex inside the query rectangle.
    for (i in positions.indices step 2) {
        val x = positions[i]
        val y = -positions[i + 1]
        if (x in left..right && y in top..bottom) return true
    }
    // Check if any triangle contains a corner of the rect or has an edge intersecting the rect.
    val cx = (left + right) * 0.5f
    val cy = (top + bottom) * 0.5f
    for (offset in indices.indices step 3) {
        val a = indices[offset]; val b = indices[offset + 1]; val c = indices[offset + 2]
        if (a * 2 + 1 >= positions.size || b * 2 + 1 >= positions.size || c * 2 + 1 >= positions.size) continue
        val x0 = positions[a * 2]; val y0 = -positions[a * 2 + 1]
        val x1 = positions[b * 2]; val y1 = -positions[b * 2 + 1]
        val x2 = positions[c * 2]; val y2 = -positions[c * 2 + 1]
        val minX = minOf(x0, x1, x2); val maxX = maxOf(x0, x1, x2)
        val minY = minOf(y0, y1, y2); val maxY = maxOf(y0, y1, y2)
        if (maxX < left || minX > right || maxY < top || minY > bottom) continue
        if (pointInTriangle(cx, cy, x0, y0, x1, y1, x2, y2) ||
            pointInTriangle(left, top, x0, y0, x1, y1, x2, y2) ||
            pointInTriangle(right, top, x0, y0, x1, y1, x2, y2) ||
            pointInTriangle(left, bottom, x0, y0, x1, y1, x2, y2) ||
            pointInTriangle(right, bottom, x0, y0, x1, y1, x2, y2) ||
            segmentIntersectsRect(x0, y0, x1, y1, left, top, right, bottom) ||
            segmentIntersectsRect(x1, y1, x2, y2, left, top, right, bottom) ||
            segmentIntersectsRect(x2, y2, x0, y0, left, top, right, bottom)
        ) return true
    }
    return false
}

private fun pointInTriangle(
    px: Float, py: Float,
    x0: Float, y0: Float,
    x1: Float, y1: Float,
    x2: Float, y2: Float,
): Boolean {
    if (abs((x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)) < 1e-8f) return false
    val c0 = (x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)
    val c1 = (x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)
    val c2 = (x0 - x2) * (py - y2) - (y0 - y2) * (px - x2)
    val hasNeg = c0 < -1e-4f || c1 < -1e-4f || c2 < -1e-4f
    val hasPos = c0 > 1e-4f || c1 > 1e-4f || c2 > 1e-4f
    return !(hasNeg && hasPos)
}

/** Liang-Barsky segment-AABB intersection test. */
private fun segmentIntersectsRect(
    x0: Float, y0: Float, x1: Float, y1: Float,
    left: Float, top: Float, right: Float, bottom: Float,
): Boolean {
    val dx = x1 - x0
    val dy = y1 - y0
    var t0 = 0f
    var t1 = 1f
    val p = floatArrayOf(-dx, dx, -dy, dy)
    val q = floatArrayOf(x0 - left, right - x0, y0 - top, bottom - y0)
    for (i in 0 until 4) {
        if (abs(p[i]) < 1e-9f) {
            if (q[i] < 0f) return false
        } else {
            val t = q[i] / p[i]
            if (p[i] < 0f) {
                if (t > t1) return false
                if (t > t0) t0 = t
            } else {
                if (t < t0) return false
                if (t < t1) t1 = t
            }
        }
    }
    return t0 <= t1
}

private fun executeWorkspaceAudit(queries: WorkspaceQueries, request: JsonObject): JsonObject {
    val snapshot = queries.snapshot()
    val puppet = requireNotNull(queries.currentPuppet()) { "No workspace is loaded" }
    val includeKeyforms = request.optBool("include_keyforms", default = true)
    val maxIssues = request.optInt("max_issues_per_category") ?: 100

    // 1. Geometry audit: degenerate and inverted triangles at rest and keyforms.
    var restDegenerateTotal = 0
    var keyformDegenerateTotal = 0
    var keyformInvertedTotal = 0
    val affectedTargets = LinkedHashSet<String>()
    val geometryIssues = mutableListOf<JsonObject>()
    val areaEps = 1e-6f

    fun signedTwiceArea(positions: FloatArray, a: Int, b: Int, c: Int): Float {
        if (a * 2 + 1 >= positions.size || b * 2 + 1 >= positions.size || c * 2 + 1 >= positions.size) return Float.NaN
        val x0 = positions[a * 2]; val y0 = positions[a * 2 + 1]
        val x1 = positions[b * 2]; val y1 = positions[b * 2 + 1]
        val x2 = positions[c * 2]; val y2 = positions[c * 2 + 1]
        if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) {
            return Float.NaN
        }
        return (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0)
    }

    for (drawable in puppet.drawables) {
        val mesh = drawable.mesh ?: continue
        val triCount = mesh.indices.size / 3
        if (triCount == 0) continue
        val restSigns = IntArray(triCount)
        var restDegenerate = 0
        for (t in 0 until triCount) {
            val area = signedTwiceArea(mesh.positions, mesh.indices[t * 3], mesh.indices[t * 3 + 1], mesh.indices[t * 3 + 2])
            if (!area.isFinite() || abs(area) < areaEps) {
                restDegenerate++
                restSigns[t] = 0
            } else {
                restSigns[t] = if (area > 0f) 1 else -1
            }
        }
        val targetRef = "mesh:${drawable.id.raw}"
        if (restDegenerate > 0) {
            restDegenerateTotal += restDegenerate
            affectedTargets += targetRef
            if (geometryIssues.size < maxIssues) {
                geometryIssues += buildJsonObject {
                    put("target", targetRef)
                    put("location", "rest")
                    put("degenerate_count", restDegenerate)
                    put("inverted_count", 0)
                }
            }
        }
        if (includeKeyforms) {
            val grid = drawable.geometryGrid
            if (grid != null && grid.cells.isNotEmpty()) {
                val posed = FloatArray(mesh.positions.size)
                for (cell in grid.cells) {
                    val deltas = cell.form.positionDeltas
                    if (deltas.size != mesh.positions.size) continue
                    for (i in posed.indices) posed[i] = mesh.positions[i] + deltas[i]
                    var kfDegenerate = 0
                    var kfInverted = 0
                    for (t in 0 until triCount) {
                        val area = signedTwiceArea(posed, mesh.indices[t * 3], mesh.indices[t * 3 + 1], mesh.indices[t * 3 + 2])
                        if (!area.isFinite() || abs(area) < areaEps) {
                            kfDegenerate++
                        } else if (restSigns[t] != 0 && area * restSigns[t] < -areaEps) {
                            kfInverted++
                        }
                    }
                    if (kfDegenerate > 0 || kfInverted > 0) {
                        keyformDegenerateTotal += kfDegenerate
                        keyformInvertedTotal += kfInverted
                        affectedTargets += targetRef
                        if (geometryIssues.size < maxIssues) {
                            geometryIssues += buildJsonObject {
                                put("target", targetRef)
                                put("location", "keyform")
                                putJsonObject("key") {
                                    grid.axes.forEachIndexed { axisIdx, axis ->
                                        val keyIdx = cell.coordinate.getOrNull(axisIdx) ?: return@forEachIndexed
                                        axis.keys.getOrNull(keyIdx)?.let { put(axis.parameterId.raw, it) }
                                    }
                                }
                                put("degenerate_count", kfDegenerate)
                                put("inverted_count", kfInverted)
                            }
                        }
                    }
                }
            }
        }
    }

    // 2. Unbound parameters audit.
    val boundParameters = collectBoundParameterIds(puppet)
    val allParameterIds = puppet.parameters.mapTo(LinkedHashSet()) { it.id.raw }
    val unboundParameters = puppet.parameters
        .filter { it.id.raw !in boundParameters }
        .map { it.id.raw }

    // 3. Physics audit: inactive groups & saturation / missing parameter diagnostics.
    val physicsGroups = queries.listPhysics()
    val inactiveGroups = mutableListOf<JsonObject>()
    val saturatedGroups = mutableListOf<JsonObject>()
    for (group in physicsGroups) {
        val reasons = mutableListOf<String>()
        if (!group.enabled) reasons += "disabled"
        group.issue?.let { reasons += it.message }
        group.shadowedBy?.let { reasons += "shadowed_by:$it" }
        if (group.setting.inputs.isEmpty()) reasons += "no_inputs"
        if (group.setting.outputs.isEmpty()) reasons += "no_outputs"
        if (group.setting.segments.isEmpty()) reasons += "no_segments"
        if (!group.active || reasons.isNotEmpty()) {
            if (inactiveGroups.size < maxIssues) {
                inactiveGroups += buildJsonObject {
                    put("id", group.id)
                    put("name", group.setting.name)
                    put("enabled", group.enabled)
                    put("active", group.active)
                    putJsonArray("reasons") { reasons.distinct().forEach { add(JsonPrimitive(it)) } }
                }
            }
        }

        val satReasons = mutableListOf<String>()
        val inputWeightSum = group.setting.inputs.sumOf { it.weight.toDouble() }
        if (inputWeightSum > 100.0 + 1e-3) satReasons += "input_weight_sum:${"%.1f".format(java.util.Locale.ROOT, inputWeightSum)}"
        val maxOutputScale = group.setting.outputs.maxOfOrNull { abs(it.scale) } ?: 0f
        if (maxOutputScale > 50f) satReasons += "high_output_scale:${"%.2f".format(java.util.Locale.ROOT, maxOutputScale)}"
        val missingInputs = group.setting.inputs.map { it.parameter }.filter { it !in allParameterIds }.distinct()
        if (missingInputs.isNotEmpty()) satReasons += "missing_inputs:${missingInputs.joinToString(",")}"
        val missingOutputs = group.setting.outputs.map { it.parameter }.filter { it !in allParameterIds }.distinct()
        if (missingOutputs.isNotEmpty()) satReasons += "missing_outputs:${missingOutputs.joinToString(",")}"
        if (satReasons.isNotEmpty() && saturatedGroups.size < maxIssues) {
            saturatedGroups += buildJsonObject {
                put("id", group.id)
                put("name", group.setting.name)
                put("input_weight_sum", inputWeightSum)
                put("max_output_scale", maxOutputScale)
                putJsonArray("reasons") { satReasons.forEach { add(JsonPrimitive(it)) } }
            }
        }
    }

    // 4. Existing quality reports (overrides, regeneration, skeleton).
    val overrideReport = GeneratedOverrideQuality.report(
        queries.generatedOverrideIssues(),
        queries.supersededEntryNotes(),
        queries.seeThroughNotes(),
    )
    val regenerationReport = RegenerationQuality.report(
        queries.regenerationIssues(),
        queries.staleRegenerations(),
    )
    val skeletonReport = SkeletonBindingQuality.report(queries.skeletonBindingIssues())

    val degenerateTotal = restDegenerateTotal + keyformDegenerateTotal
    val errorCount = (if (degenerateTotal > 0) 1 else 0) + (if (keyformInvertedTotal > 0) 1 else 0)
    val warningCount = unboundParameters.size + inactiveGroups.size + saturatedGroups.size

    return buildJsonObject {
        put("project_id", requireNotNull(snapshot.projectId))
        put("state", snapshot.state)
        snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
        put("ok", errorCount == 0)
        putJsonObject("summary") {
            put("error_count", errorCount)
            put("warning_count", warningCount)
            put("degenerate_triangles", degenerateTotal)
            put("inverted_triangles", keyformInvertedTotal)
            put("unbound_parameters", unboundParameters.size)
            put("inactive_physics_groups", inactiveGroups.size)
            put("saturated_physics_groups", saturatedGroups.size)
        }
        putJsonObject("geometry") {
            put("rest_degenerate_triangles", restDegenerateTotal)
            put("keyform_degenerate_triangles", keyformDegenerateTotal)
            put("keyform_inverted_triangles", keyformInvertedTotal)
            put("affected_targets", JsonArray(affectedTargets.map(::JsonPrimitive)))
            put("issues", JsonArray(geometryIssues))
        }
        putJsonObject("parameters") {
            put("total", puppet.parameters.size)
            put("bound", puppet.parameters.size - unboundParameters.size)
            put("unbound", JsonArray(unboundParameters.take(maxIssues).map(::JsonPrimitive)))
        }
        putJsonObject("physics") {
            put("total_groups", physicsGroups.size)
            put("active_groups", physicsGroups.count { it.active })
            put("inactive_groups", JsonArray(inactiveGroups))
            put("saturated_groups", JsonArray(saturatedGroups))
        }
        putJsonObject("quality") {
            put("overrides", overrideReport)
            put("regeneration", regenerationReport)
            put("skeleton", skeletonReport)
        }
    }
}

private fun collectBoundParameterIds(puppet: PuppetModel): Set<String> {
    val bound = HashSet<String>()
    fun addChannels(channels: ChannelGrids) {
        channels.gridsByChannel.values.forEach { grid ->
            grid.axes.forEach { bound += it.parameterId.raw }
        }
    }
    for (drawable in puppet.drawables) {
        drawable.geometryGrid?.axes?.forEach { bound += it.parameterId.raw }
        drawable.blendShapes.forEach { bound += it.parameterId.raw }
        addChannels(drawable.channelGrids)
    }
    for (deformer in puppet.deformers) {
        when (deformer) {
            is Deformer.Warp -> {
                deformer.geometryGrid?.axes?.forEach { bound += it.parameterId.raw }
                deformer.blendShapes.forEach { bound += it.parameterId.raw }
            }
            is Deformer.Rotation -> {
                deformer.geometryGrid?.axes?.forEach { bound += it.parameterId.raw }
                deformer.blendShapes.forEach { bound += it.parameterId.raw }
            }
        }
        addChannels(deformer.channelGrids)
    }
    for (part in puppet.parts) {
        addChannels(part.channelGrids)
        part.blendShapes.forEach { bound += it.parameterId.raw }
    }
    return bound
}

private fun executeRenderMotion(
    queries: WorkspaceQueries,
    request: JsonObject,
    sandboxDir: Path,
): JsonObject {
    val snapshot = queries.snapshot()
    val model = requireNotNull(queries.hitAreaModel()) { "No workspace is loaded" }
    val clipId = request.optString("clip_id")
    val sweepArray = request.optArray("sweep")
    require((clipId != null) xor (sweepArray != null)) { "Provide exactly one of clip_id or sweep" }

    val format = request.optString("format") ?: "contact_sheet"
    val fps = request.optDouble("fps") ?: 12.0
    require(fps.isFinite() && fps in 1.0..60.0) { "fps must be between 1 and 60" }

    val background = when (request.optString("background") ?: "transparent") {
        "checkerboard" -> WorkspaceViewBackground.CHECKERBOARD
        else -> WorkspaceViewBackground.TRANSPARENT
    }
    val defaultLongEdge = if (format == "contact_sheet") 256 else 512
    val targetLongEdge = request.optInt("target_long_edge") ?: defaultLongEdge
    require(targetLongEdge in 64..2048) { "target_long_edge must be between 64 and 2048" }

    val viewFrame = request.optArray("viewport")?.let { arr ->
        val l = arr[0].jsonPrimitive.float; val t = arr[1].jsonPrimitive.float
        val r = arr[2].jsonPrimitive.float; val b = arr[3].jsonPrimitive.float
        require(listOf(l, t, r, b).all(Float::isFinite) && r > l && b > t) { "viewport must be finite [left, top, right, bottom] with positive size" }
        WorkspaceViewFrame.CanvasRect(Bounds(l, t, r, b))
    } ?: WorkspaceViewFrame.CanvasRect(
        Bounds(
            0f,
            0f,
            model.analysis.source.widthPx.coerceAtLeast(1).toFloat(),
            model.analysis.source.heightPx.coerceAtLeast(1).toFloat(),
        ),
    )

    val outputPath = request.optString("output_path")
    val defaults = model.rig.puppet.parameters.associate { it.id.raw to it.default }

    val sourceKind: String
    val start: Double
    val end: Double
    val loop: Boolean
    val sampler: (Double) -> Map<String, Float>

    if (clipId != null) {
        val clip = queries.motionClips().firstOrNull { it.id == clipId }
            ?: throw IllegalArgumentException("Motion clip not found: $clipId")
        sourceKind = "clip"
        start = request.optDouble("start") ?: 0.0
        end = request.optDouble("end") ?: clip.duration.toDouble()
        loop = request.optBool("loop", default = clip.loop)
        sampler = { t ->
            MotionClips.sampleAll(clip, t, loop).mapKeys { it.key.raw }
        }
    } else {
        sourceKind = "sweep"
        val keyframes = parseSweepKeyframes(sweepArray!!, defaults)
        start = request.optDouble("start") ?: keyframes.first().first
        end = request.optDouble("end") ?: keyframes.last().first
        loop = request.optBool("loop", default = true)
        sampler = { t -> sampleSweep(keyframes, t) }
    }

    require(start.isFinite() && end.isFinite() && start >= 0.0 && end >= start) {
        "start and end must be finite with 0 <= start <= end"
    }

    val duration = end - start
    val frameCount = if (duration <= 1e-9) 1 else (floor(duration * fps + 1e-9).toInt() + 1)
    require(frameCount in 1..120) {
        "Motion capture frame count ($frameCount) exceeds maximum 120 frames; shorten [start, end] or reduce fps"
    }
    val sampleTimes = List(frameCount) { idx ->
        if (frameCount == 1) start else minOf(end, start + idx.toDouble() / fps)
    }

    val includeLayerIds = snapshot.layers.filter { it.visible && !it.deleted }.mapTo(HashSet()) { it.id }
    val renderedFrames = ArrayList<Pair<Double, java.awt.image.BufferedImage>>(frameCount)
    val telemetryFrames = ArrayList<JsonObject>(frameCount)
    val trackedParams = LinkedHashMap<String, MutableList<Float>>()

    for ((idx, t) in sampleTimes.withIndex()) {
        WorkspaceQueries.interrupted()
        val sampled = sampler(t)
        sampled.forEach { (k, v) -> trackedParams.getOrPut(k) { ArrayList(frameCount) }.add(v) }
        val img = WorkspaceViewRenderer.renderMotionFrame(
            model = model,
            parameters = sampled,
            includeLayerIds = includeLayerIds,
            frame = viewFrame,
            background = background,
            targetLongEdge = targetLongEdge,
        )
        renderedFrames += t to img
        telemetryFrames += buildJsonObject {
            put("index", idx)
            put("time", t)
            putJsonObject("parameters") {
                sampled.toSortedMap().forEach { (k, v) -> put(k, v) }
            }
        }
    }

    val delayMs = (1000.0 / fps).roundToInt().coerceAtLeast(16)
    val outWidth: Int
    val outHeight: Int
    val writtenPaths: List<Path>

    when (format) {
        "contact_sheet" -> {
            val sheet = WorkspaceViewRenderer.composeMotionContactSheet(renderedFrames)
            outWidth = sheet.width
            outHeight = sheet.height
            writtenPaths = WorkspaceViewCaptureSandbox.writeFiles(
                sandboxDir, "view_render_motion", listOf(WorkspaceViewRenderer.encodePng(sheet)), "png", outputPath,
            )
        }
        "frames" -> {
            outWidth = renderedFrames.first().second.width
            outHeight = renderedFrames.first().second.height
            val pngs = renderedFrames.map { WorkspaceViewRenderer.encodePng(it.second) }
            writtenPaths = WorkspaceViewCaptureSandbox.writeFiles(
                sandboxDir, "view_render_motion", pngs, "png", outputPath,
            )
        }
        "gif" -> {
            outWidth = renderedFrames.first().second.width
            outHeight = renderedFrames.first().second.height
            val gifBytes = WorkspaceViewRenderer.encodeAnimatedGif(renderedFrames.map { it.second }, delayMs, loop)
            writtenPaths = WorkspaceViewCaptureSandbox.writeFiles(
                sandboxDir, "view_render_motion", listOf(gifBytes), "gif", outputPath,
            )
        }
        "apng" -> {
            outWidth = renderedFrames.first().second.width
            outHeight = renderedFrames.first().second.height
            val apngBytes = WorkspaceViewRenderer.encodeApng(renderedFrames.map { it.second }, delayMs, loop)
            writtenPaths = WorkspaceViewCaptureSandbox.writeFiles(
                sandboxDir, "view_render_motion", listOf(apngBytes), "apng", outputPath,
            )
        }
        else -> throw IllegalArgumentException("Unsupported motion format: $format")
    }

    return buildJsonObject {
        put("project_id", requireNotNull(snapshot.projectId))
        put("state", snapshot.state)
        snapshot.historyHeadNodeId?.let { put("history_node_id", it) }
        put("format", format)
        put("source", sourceKind)
        clipId?.let { put("clip_id", it) }
        put("start", start)
        put("end", end)
        put("fps", fps)
        put("frame_count", frameCount)
        put("width", outWidth)
        put("height", outHeight)
        put("file_path", writtenPaths.first().toString())
        put("file_paths", JsonArray(writtenPaths.map { JsonPrimitive(it.toString()) }))
        put("frames", JsonArray(telemetryFrames))
        putJsonObject("parameter_ranges") {
            trackedParams.toSortedMap().forEach { (paramId, vals) ->
                putJsonObject(paramId) {
                    put("min", vals.min())
                    put("max", vals.max())
                    put("start", vals.first())
                    put("end", vals.last())
                }
            }
        }
    }
}

private fun parseSweepKeyframes(
    sweep: JsonArray,
    defaults: Map<String, Float>,
): List<Pair<Double, Map<String, Float>>> {
    require(sweep.size in 2..64) { "sweep requires between 2 and 64 keyframes" }
    val times = sweep.map { it.jsonObject.getValue("time").jsonPrimitive.double }
    require(times.all { it.isFinite() && it >= 0.0 } && times.zipWithNext().all { it.first < it.second }) {
        "sweep keyframe times must be finite, non-negative, and strictly increasing"
    }
    val rawPoses = sweep.map { kf ->
        kf.jsonObject.getValue("parameters").jsonObject.mapValues { (_, v) ->
            v.jsonPrimitive.float.also { require(it.isFinite()) { "sweep parameter values must be finite" } }
        }
    }
    val trackedKeys = rawPoses.flatMap { it.keys }.distinct()
    require(trackedKeys.isNotEmpty()) { "sweep keyframes must specify at least one parameter" }
    val carry = trackedKeys.associateWith { defaults[it] ?: 0f }.toMutableMap()
    return times.indices.map { i ->
        carry.putAll(rawPoses[i])
        times[i] to carry.toMap()
    }
}

private fun sampleSweep(keyframes: List<Pair<Double, Map<String, Float>>>, time: Double): Map<String, Float> {
    if (time <= keyframes.first().first) return keyframes.first().second
    if (time >= keyframes.last().first) return keyframes.last().second
    for (i in 0 until keyframes.lastIndex) {
        val (t0, p0) = keyframes[i]
        val (t1, p1) = keyframes[i + 1]
        if (time <= t1) {
            val alpha = ((time - t0) / (t1 - t0)).toFloat().coerceIn(0f, 1f)
            return p0.keys.associateWith { k ->
                val v0 = p0.getValue(k)
                val v1 = p1.getValue(k)
                v0 + (v1 - v0) * alpha
            }
        }
    }
    return keyframes.last().second
}

object WorkspaceAgentExtrasSchemas {
    private val s = WorkspaceResultSchema
    private val number = schemaNumber()
    private val pose = s.dictionary(s.number())

    val fallbackInspectRequest: JsonObject = s.obj(mapOf(
        "scope" to s.string(),
        "query" to s.string(),
        "target" to s.string(),
        "parent" to s.string(),
        "role" to s.string(),
        "offset" to s.integer(0),
        "limit" to s.integer(1),
    ), emptySet())

    val fallbackMotionSampleRequest: JsonObject = s.obj(mapOf(
        "id" to s.handle(),
        "time" to s.number(0),
        "loop" to s.boolean(),
    ), setOf("id", "time"))

    fun queryBatchRequest(
        inspectSchema: JsonObject,
        motionSampleSchema: JsonObject,
        meshTopologySchema: JsonObject,
    ): JsonObject {
        fun variant(op: String, reqSchema: JsonObject) = s.obj(mapOf(
            "id" to s.handle(),
            "operation" to s.constant(op),
            "request" to reqSchema,
        ), setOf("operation", "request"))
        return s.obj(mapOf(
            "queries" to s.array(
                s.union(listOf(
                    variant("workspace_inspect", inspectSchema),
                    variant("motion_sample", motionSampleSchema),
                    variant("mesh_get_topology", meshTopologySchema),
                )),
                1,
                32,
            ),
            "continue_on_error" to s.boolean(),
        ), setOf("queries"))
    }

    val queryBatchResult: JsonObject = s.obj(mapOf(
        "project_id" to s.nullable(s.handle()),
        "state" to s.handle(),
        "history_node_id" to s.handle(),
        "results" to s.array(
            s.obj(mapOf(
                "index" to s.integer(0),
                "id" to s.handle(),
                "operation" to s.choices("workspace_inspect", "motion_sample", "mesh_get_topology"),
                "ok" to s.boolean(),
                "data" to s.union(listOf(
                    requireNotNull(WorkspaceInspectionResultSchemas.forOperation("workspace_inspect")),
                    requireNotNull(WorkspaceAnimationResultSchemas.forOperation("motion_sample")),
                    WorkspaceMeshTopology.result,
                )),
                "error" to s.string(),
            ), setOf("index", "operation", "ok")),
            1,
            32,
        ),
    ), setOf("project_id", "state", "results"))

    val spatialQueryRequest: JsonObject = s.obj(mapOf(
        "point" to s.vector(2),
        "rect" to s.vector(4),
        "parameters" to pose,
        "include_hidden" to s.boolean(),
        "include_deformers" to s.boolean(),
    ), emptySet())

    private val spatialLayerHit = s.obj(mapOf(
        "layer_id" to s.handle(),
        "name" to s.string(),
        "target" to s.handle(),
        "draw_order" to s.number(),
        "opacity" to s.number(),
        "visible" to s.boolean(),
        "bounds" to s.vector(4),
        "parent_deformer_id" to s.handle(),
    ), setOf("layer_id", "name", "target", "draw_order", "opacity", "visible", "bounds"))

    private val spatialMeshHit = s.obj(mapOf(
        "target" to s.handle(),
        "id" to s.handle(),
        "name" to s.string(),
        "layer_id" to s.handle(),
        "draw_order" to s.number(),
        "opacity" to s.number(),
        "visible" to s.boolean(),
        "bounds" to s.vector(4),
        "parent_deformer_id" to s.handle(),
    ), setOf("target", "id", "name", "draw_order", "opacity", "visible", "bounds"))

    private val spatialDeformerHit = s.obj(mapOf(
        "target" to s.handle(),
        "id" to s.handle(),
        "kind" to s.choices("warp", "rotation"),
        "name" to s.string(),
        "parent_id" to s.handle(),
        "bounds" to s.vector(4),
    ), setOf("target", "id", "kind", "name", "bounds"))

    val spatialQueryResult: JsonObject = s.obj(mapOf(
        "project_id" to s.handle(),
        "state" to s.handle(),
        "history_node_id" to s.handle(),
        "mode" to s.choices("point", "rect"),
        "query" to s.array(number, 2, 4),
        "parameters" to pose,
        "layers" to s.array(spatialLayerHit),
        "meshes" to s.array(spatialMeshHit),
        "deformers" to s.array(spatialDeformerHit),
    ), setOf("project_id", "state", "mode", "query", "parameters", "layers", "meshes", "deformers"))

    val auditRequest: JsonObject = s.obj(mapOf(
        "include_keyforms" to s.boolean(),
        "max_issues_per_category" to s.integer(1, 500),
    ), emptySet())

    private val geometryAuditIssue = s.obj(mapOf(
        "target" to s.handle(),
        "location" to s.choices("rest", "keyform"),
        "key" to pose,
        "degenerate_count" to s.integer(0),
        "inverted_count" to s.integer(0),
    ), setOf("target", "location", "degenerate_count", "inverted_count"))

    private val inactivePhysicsGroup = s.obj(mapOf(
        "id" to s.handle(),
        "name" to s.string(),
        "enabled" to s.boolean(),
        "active" to s.boolean(),
        "reasons" to s.array(s.string()),
    ))

    private val saturatedPhysicsGroup = s.obj(mapOf(
        "id" to s.handle(),
        "name" to s.string(),
        "input_weight_sum" to s.number(),
        "max_output_scale" to s.number(),
        "reasons" to s.array(s.string()),
    ))

    val auditResult: JsonObject = s.obj(mapOf(
        "project_id" to s.handle(),
        "state" to s.handle(),
        "history_node_id" to s.handle(),
        "ok" to s.boolean(),
        "summary" to s.obj(mapOf(
            "error_count" to s.integer(0),
            "warning_count" to s.integer(0),
            "degenerate_triangles" to s.integer(0),
            "inverted_triangles" to s.integer(0),
            "unbound_parameters" to s.integer(0),
            "inactive_physics_groups" to s.integer(0),
            "saturated_physics_groups" to s.integer(0),
        )),
        "geometry" to s.obj(mapOf(
            "rest_degenerate_triangles" to s.integer(0),
            "keyform_degenerate_triangles" to s.integer(0),
            "keyform_inverted_triangles" to s.integer(0),
            "affected_targets" to s.array(s.handle()),
            "issues" to s.array(geometryAuditIssue),
        )),
        "parameters" to s.obj(mapOf(
            "total" to s.integer(0),
            "bound" to s.integer(0),
            "unbound" to s.array(s.handle()),
        )),
        "physics" to s.obj(mapOf(
            "total_groups" to s.integer(0),
            "active_groups" to s.integer(0),
            "inactive_groups" to s.array(inactivePhysicsGroup),
            "saturated_groups" to s.array(saturatedPhysicsGroup),
        )),
        "quality" to s.obj(mapOf(
            "overrides" to WorkspaceQualitySchemas.generatedOverrides,
            "regeneration" to WorkspaceQualitySchemas.regeneration,
            "skeleton" to WorkspaceQualitySchemas.skeleton,
        )),
    ), setOf("project_id", "state", "ok", "summary", "geometry", "parameters", "physics", "quality"))

    private val sweepKeyframe = s.obj(mapOf(
        "time" to s.number(0),
        "parameters" to pose,
    ), setOf("time", "parameters"))

    val renderMotionRequest: JsonObject = s.obj(mapOf(
        "clip_id" to s.handle(),
        "sweep" to s.array(sweepKeyframe, 2, 64),
        "start" to s.number(0),
        "end" to s.number(0),
        "fps" to s.number(1, 60),
        "viewport" to s.vector(4),
        "target_long_edge" to s.integer(64, 2048),
        "background" to s.choices("transparent", "checkerboard"),
        "format" to s.choices("contact_sheet", "frames", "gif", "apng"),
        "output_path" to s.handle(),
        "loop" to s.boolean(),
    ), emptySet())

    private val motionFrameTelemetry = s.obj(mapOf(
        "index" to s.integer(0),
        "time" to s.number(0),
        "parameters" to pose,
    ))

    private val parameterRangeTelemetry = s.obj(mapOf(
        "min" to s.number(),
        "max" to s.number(),
        "start" to s.number(),
        "end" to s.number(),
    ))

    val renderMotionResult: JsonObject = s.obj(mapOf(
        "project_id" to s.handle(),
        "state" to s.handle(),
        "history_node_id" to s.handle(),
        "format" to s.choices("contact_sheet", "frames", "gif", "apng"),
        "source" to s.choices("clip", "sweep"),
        "clip_id" to s.handle(),
        "start" to s.number(0),
        "end" to s.number(0),
        "fps" to s.number(1, 60),
        "frame_count" to s.integer(1, 120),
        "width" to s.integer(1),
        "height" to s.integer(1),
        "file_path" to s.string(),
        "file_paths" to s.array(s.string(), 1, 120),
        "frames" to s.array(motionFrameTelemetry, 1, 120),
        "parameter_ranges" to s.dictionary(parameterRangeTelemetry),
    ), setOf(
        "project_id", "state", "format", "source", "start", "end", "fps", "frame_count",
        "width", "height", "file_path", "file_paths", "frames", "parameter_ranges",
    ))
}
