package io.github.psd2live.core

import io.github.psd2live.algorithms.simulation.*
import io.github.psd2live.core.modifier.BakedWeightInput
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSimulationWeights
import io.github.psd2live.core.sim.CollisionVertexKind
import io.github.psd2live.core.sim.CollisionVertexPaint
import io.github.psd2live.core.sim.SimCollisionPaint
import io.github.psd2live.core.sim.SimMeshCollisionPaint
import io.github.psd2live.document.RigCollider
import io.github.psd2live.document.RigEditOverlay
import io.github.psd2live.document.RigKeyformSetEdit
import io.github.psd2live.document.RigMeshCollider
import io.github.psd2live.document.RigTargetKind
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.restMeshesToCanvasSpaceRig
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Unified rest-space spatial anchoring and remesh resampling across all vertex- and boundary-edge-indexed
 * structures in [RigEditOverlay] and [RigModifierStack].
 */
internal object MeshSpatialResampler {
    const val REST_POSITIONS_KEY = "rest_positions"
    const val HITS_A_ANCHORS_KEY = "hits_a_anchors"
    const val HITS_B_ANCHORS_KEY = "hits_b_anchors"
    const val TRIANGLE_ANCHORS_KEY = "triangle_anchors"
    const val POINT_ANCHOR_X = "rx"
    const val POINT_ANCHOR_Y = "ry"

    private const val ANCHOR_DRIFT_TOLERANCE = 0.03f
    private const val CANVAS_GEOMETRY_RELATIVE_BITS = 20

    data class MeshTransition(
        val meshId: String,
        val oldCanvasPositions: FloatArray,
        val oldIndices: IntArray,
        val newCanvasPositions: FloatArray,
        val newIndices: IntArray,
    ) {
        val oldCount: Int get() = oldCanvasPositions.size / 2
        val newCount: Int get() = newCanvasPositions.size / 2
        val oldNorm: FloatArray by lazy { RigSimulationWeights.normalizedRestPositions(oldCanvasPositions) }
        val newNorm: FloatArray by lazy { RigSimulationWeights.normalizedRestPositions(newCanvasPositions) }
        val sources: List<VertexSource> by lazy {
            if (oldCount <= 0 || newCount <= 0) emptyList()
            else RasterMeshJournal.prepare(
                DrawableMesh(oldCanvasPositions, FloatArray(oldCanvasPositions.size), oldIndices),
                DrawableMesh(newCanvasPositions, FloatArray(newCanvasPositions.size), newIndices),
            ).sources
        }
    }

    /** Builds canvas-space [MeshTransition] entries for every mesh in [changedIds] whose topology or positions changed. */
    fun transitionsBetween(previousPuppet: PuppetModel, rebuiltPuppet: PuppetModel, changedIds: Set<String>? = null): Map<String, MeshTransition> {
        val prevCanvas = restMeshesToCanvasSpaceRig(previousPuppet).drawables.associateBy { it.id.raw }
        val nextCanvas = restMeshesToCanvasSpaceRig(rebuiltPuppet).drawables.associateBy { it.id.raw }
        val candidates = changedIds ?: (prevCanvas.keys intersect nextCanvas.keys)
        val out = LinkedHashMap<String, MeshTransition>()
        for (id in candidates) {
            val oldMesh = prevCanvas[id]?.mesh ?: continue
            val newMesh = nextCanvas[id]?.mesh ?: continue
            if (oldMesh.positions.contentEquals(newMesh.positions) && oldMesh.indices.contentEquals(newMesh.indices)) continue
            out[id] = MeshTransition(id, oldMesh.positions, oldMesh.indices, newMesh.positions, newMesh.indices)
        }
        return out
    }

    /** Computes sorted boundary edges `[vLo0, vHi0, vLo1, vHi1, ...]` matching `SimulationObstacleOverlay.meshBoundaryEdges`. */
    fun boundaryEdges(indices: IntArray): IntArray {
        val counts = HashMap<Long, Int>(indices.size)
        var t = 0
        while (t + 2 < indices.size) {
            val a = indices[t]; val b = indices[t + 1]; val c = indices[t + 2]
            t += 3
            for ((u, v) in arrayOf(a to b, b to c, c to a)) {
                val lo = minOf(u, v); val hi = maxOf(u, v)
                val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        val keys = counts.entries.filter { it.value == 1 }.map { it.key }.sorted()
        val out = IntArray(keys.size * 2)
        var k = 0
        for (key in keys) {
            out[k++] = (key ushr 32).toInt()
            out[k++] = (key and 0xFFFFFFFFL).toInt()
        }
        return out
    }

    /** Computes normalized `[x0, y0, x1, y1, ...]` rest anchors for [openEdges] on [positions]/[indices]. */
    fun captureOpenEdgeAnchors(openEdges: List<Int>, positions: FloatArray, indices: IntArray): List<Float> {
        val count = positions.size / 2
        if (openEdges.isEmpty() || count <= 0) return emptyList()
        val boundary = boundaryEdges(indices)
        val edgeCount = boundary.size / 2
        val norm = RigSimulationWeights.normalizedRestPositions(positions)
        val anchors = ArrayList<Float>(openEdges.size * 4)
        for (eIdx in openEdges.distinct().sorted()) {
            if (eIdx !in 0 until edgeCount) continue
            val u = boundary[eIdx * 2]; val v = boundary[eIdx * 2 + 1]
            if (u !in 0 until count || v !in 0 until count) continue
            anchors.add(norm[u * 2]); anchors.add(norm[u * 2 + 1])
            anchors.add(norm[v * 2]); anchors.add(norm[v * 2 + 1])
        }
        return anchors
    }

    /** Captures normalized `[ax, ay, bx, by]` rest anchors for vertices `vertexA` and `vertexB` on [positions]. */
    fun captureVertexPairAnchors(vertexA: Int, vertexB: Int, positions: FloatArray): FloatArray? {
        val count = positions.size / 2
        if (count <= 0 || vertexA !in 0 until count || vertexB !in 0 until count) return null
        val norm = RigSimulationWeights.normalizedRestPositions(positions)
        return floatArrayOf(norm[vertexA * 2], norm[vertexA * 2 + 1], norm[vertexB * 2], norm[vertexB * 2 + 1])
    }

    /**
     * Resamples all side-table, modifier-stack, and (when [resampleJournal] is true) journaled per-vertex/per-edge
     * data in [overlay] across [transitions].
     */
    fun resampleOverlay(
        overlay: RigEditOverlay,
        transitions: Map<String, MeshTransition>,
        resampleJournal: Boolean = false,
        migrateSimBakes: Boolean = true,
    ): RigEditOverlay {
        if (transitions.isEmpty()) return overlay

        val nextSkeleton = overlay.skeleton?.let { sk ->
            if (sk.manualWeights.keys.none { it in transitions }) sk
            else sk.copy(
                manualWeights = sk.manualWeights.mapValues { (meshId, wm) ->
                    val tr = transitions[meshId] ?: return@mapValues wm
                    wm.resampleTo(tr.newCanvasPositions, tr.newIndices)
                }
            )
        }

        val nextColliders = if (overlay.colliders.none { it.meshId in transitions }) overlay.colliders
        else overlay.colliders.map { col ->
            val tr = col.meshId?.let { transitions[it] } ?: return@map col
            resampleRigCollider(col, tr)
        }

        val nextMeshColliders = if (overlay.meshColliders.none { it.meshId in transitions }) overlay.meshColliders
        else overlay.meshColliders.map { mc ->
            val tr = transitions[mc.meshId] ?: return@map mc
            resampleRigMeshCollider(mc, tr)
        }

        val nextSimEdits = if (overlay.simEdits.isEmpty()) overlay.simEdits
        else overlay.simEdits.map { sim -> resampleSimEdit(sim, transitions, migrateSimBakes) }

        val nextModifierStack = overlay.modifierStack?.let { raw ->
            val stack = RigModifierStack.fromJson(raw)
            val updated = resampleModifierStack(stack, transitions, migrateSimBakes)
            if (updated == stack) raw else updated.toJson()
        }

        val nextKeyformSetEdits = if (!resampleJournal || overlay.keyformSetEdits.isEmpty()) overlay.keyformSetEdits
        else overlay.keyformSetEdits.map { edit -> resampleKeyformSetEdit(edit, transitions) }

        val nextJournal = if (!resampleJournal || overlay.authoringJournal.isEmpty()) overlay.authoringJournal
        else overlay.authoringJournal.map { entry -> resampleJournalEntry(entry, transitions) }

        return overlay.copy(
            skeleton = nextSkeleton,
            colliders = nextColliders,
            meshColliders = nextMeshColliders,
            simEdits = nextSimEdits,
            modifierStack = nextModifierStack,
            keyformSetEdits = nextKeyformSetEdits,
            authoringJournal = nextJournal,
        )
    }

    private fun lookupTransition(transitions: Map<String, MeshTransition>, id: String): MeshTransition? =
        LegacyMeshIdLookup.lookup(transitions, id, transitions.keys)

    /** Normalizes a point `(x, y)` into `[0, 1]^2` relative to the axis-aligned bounding box of [positions]. */
    fun normalizePoint(x: Float, y: Float, positions: FloatArray): Pair<Float, Float> {
        val count = positions.size / 2
        if (count <= 0) return 0f to 0f
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val px = positions[i * 2]; val py = positions[i * 2 + 1]
            if (px < minX) minX = px; if (px > maxX) maxX = px
            if (py < minY) minY = py; if (py > maxY) maxY = py
        }
        val spanX = maxX - minX
        val spanY = maxY - minY
        val nx = if (spanX > 1e-6f) (x - minX) / spanX else 0f
        val ny = if (spanY > 1e-6f) (y - minY) / spanY else 0f
        return nx to ny
    }

    /** Maps a normalized `[0, 1]^2` rest-space anchor back into the bounding box of [positions]. */
    fun denormalizePoint(nx: Float, ny: Float, positions: FloatArray): Pair<Float, Float> {
        val count = positions.size / 2
        if (count <= 0) return 0f to 0f
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val x = positions[i * 2]; val y = positions[i * 2 + 1]
            if (x < minX) minX = x; if (x > maxX) maxX = x
            if (y < minY) minY = y; if (y > maxY) maxY = y
        }
        return (minX + nx * (maxX - minX)) to (minY + ny * (maxY - minY))
    }

    /** Captures normalized `[rx0, ry0, rx1, ry1, ...]` anchors for [indices] on [positions]. */
    fun captureVertexAnchors(indices: Collection<Int>, positions: FloatArray): FloatArray {
        val count = positions.size / 2
        if (indices.isEmpty() || count <= 0) return FloatArray(0)
        val norm = RigSimulationWeights.normalizedRestPositions(positions)
        val out = FloatArray(indices.size * 2)
        var k = 0
        for (idx in indices) {
            val clamped = idx.coerceIn(0, count - 1)
            out[k++] = round4(norm[clamped * 2])
            out[k++] = round4(norm[clamped * 2 + 1])
        }
        return out
    }

    /**
     * Resolves vertex hit indices against [meshPositions]: keeps [rawIndices] when valid and aligned with
     * [anchors], or remaps each normalized rest anchor onto its closest vertex when mesh topology changed.
     */
    fun remapAnchoredVertices(rawIndices: List<Int>, anchors: FloatArray?, meshPositions: FloatArray): Set<Int> {
        if (rawIndices.isEmpty()) return emptySet()
        val count = meshPositions.size / 2
        if (count <= 0) return emptySet()
        if (anchors == null || anchors.size != rawIndices.size * 2) {
            return rawIndices.toSet()
        }
        val norm = RigSimulationWeights.normalizedRestPositions(meshPositions)
        val aligned = rawIndices.indices.all { k ->
            val v = rawIndices[k]
            v in 0 until count &&
                hypot(norm[v * 2] - anchors[k * 2], norm[v * 2 + 1] - anchors[k * 2 + 1]) <= ANCHOR_DRIFT_TOLERANCE
        }
        if (aligned) return rawIndices.toSet()
        val mapped = LinkedHashSet<Int>(rawIndices.size)
        for (k in rawIndices.indices) {
            val ax = anchors[k * 2]; val ay = anchors[k * 2 + 1]
            if (!ax.isFinite() || !ay.isFinite()) continue
            var best = 0
            var bestD = Float.POSITIVE_INFINITY
            for (v in 0 until count) {
                val d = hypot(norm[v * 2] - ax, norm[v * 2 + 1] - ay)
                if (d < bestD) { bestD = d; best = v }
            }
            mapped.add(best)
        }
        return mapped
    }

    /** Captures normalized `[ax, ay, bx, by, cx, cy, ...]` rest anchors for every triangle in [indices]. */
    fun captureSliceTriangleAnchors(indices: IntArray, positions: FloatArray): FloatArray {
        val count = positions.size / 2
        val triCount = indices.size / 3
        if (count <= 0 || triCount <= 0) return FloatArray(0)
        val norm = RigSimulationWeights.normalizedRestPositions(positions)
        val out = FloatArray(triCount * 6)
        for (t in 0 until triCount) {
            val a = indices[t * 3].coerceIn(0, count - 1)
            val b = indices[t * 3 + 1].coerceIn(0, count - 1)
            val c = indices[t * 3 + 2].coerceIn(0, count - 1)
            out[t * 6] = round4(norm[a * 2]); out[t * 6 + 1] = round4(norm[a * 2 + 1])
            out[t * 6 + 2] = round4(norm[b * 2]); out[t * 6 + 3] = round4(norm[b * 2 + 1])
            out[t * 6 + 4] = round4(norm[c * 2]); out[t * 6 + 5] = round4(norm[c * 2 + 1])
        }
        return out
    }

    /** Returns true iff every slice triangle in [indices] is in bounds and matches [triAnchors] on [positions]. */
    fun sliceIndicesMatchAnchors(indices: IntArray, triAnchors: FloatArray, positions: FloatArray): Boolean {
        val count = positions.size / 2
        if (indices.size % 3 != 0 || triAnchors.size != (indices.size / 3) * 6) return false
        if (indices.any { it !in 0 until count }) return false
        val norm = RigSimulationWeights.normalizedRestPositions(positions)
        for (t in 0 until indices.size / 3) {
            for (corner in 0..2) {
                val v = indices[t * 3 + corner]
                val ax = triAnchors[t * 6 + corner * 2]
                val ay = triAnchors[t * 6 + corner * 2 + 1]
                if (hypot(norm[v * 2] - ax, norm[v * 2 + 1] - ay) > ANCHOR_DRIFT_TOLERANCE) return false
            }
        }
        return true
    }

    /**
     * Remaps a triangle subset described by normalized [triAnchors] (`6` floats per old triangle) onto
     * the triangles of [newPositions]/[newIndices], handling both coarse-to-fine and fine-to-coarse remeshes.
     */
    fun resampleSliceTriangles(triAnchors: FloatArray, newPositions: FloatArray, newIndices: IntArray): IntArray {
        val oldTriCount = triAnchors.size / 6
        val newTriCount = newIndices.size / 3
        val newVertCount = newPositions.size / 2
        if (oldTriCount <= 0 || newTriCount <= 0 || newVertCount <= 0) return IntArray(0)
        val newNorm = RigSimulationWeights.normalizedRestPositions(newPositions)
        val oldCx = FloatArray(oldTriCount)
        val oldCy = FloatArray(oldTriCount)
        val oldMinX = FloatArray(oldTriCount)
        val oldMaxX = FloatArray(oldTriCount)
        val oldMinY = FloatArray(oldTriCount)
        val oldMaxY = FloatArray(oldTriCount)
        for (s in 0 until oldTriCount) {
            val ax = triAnchors[s * 6]; val ay = triAnchors[s * 6 + 1]
            val bx = triAnchors[s * 6 + 2]; val by = triAnchors[s * 6 + 3]
            val cx = triAnchors[s * 6 + 4]; val cy = triAnchors[s * 6 + 5]
            oldCx[s] = (ax + bx + cx) / 3f
            oldCy[s] = (ay + by + cy) / 3f
            oldMinX[s] = minOf(ax, bx, cx) - 1e-3f
            oldMaxX[s] = maxOf(ax, bx, cx) + 1e-3f
            oldMinY[s] = minOf(ay, by, cy) - 1e-3f
            oldMaxY[s] = maxOf(ay, by, cy) + 1e-3f
        }
        val selected = LinkedHashSet<Int>()
        val newCx = FloatArray(newTriCount)
        val newCy = FloatArray(newTriCount)
        for (t in 0 until newTriCount) {
            val u = newIndices[t * 3]; val v = newIndices[t * 3 + 1]; val w = newIndices[t * 3 + 2]
            if (u !in 0 until newVertCount || v !in 0 until newVertCount || w !in 0 until newVertCount) continue
            val ux = newNorm[u * 2]; val uy = newNorm[u * 2 + 1]
            val vx = newNorm[v * 2]; val vy = newNorm[v * 2 + 1]
            val wx = newNorm[w * 2]; val wy = newNorm[w * 2 + 1]
            val mx = (ux + vx + wx) / 3f
            val my = (uy + vy + wy) / 3f
            newCx[t] = mx; newCy[t] = my
            var matched = false
            for (s in 0 until oldTriCount) {
                if (mx < oldMinX[s] || mx > oldMaxX[s] || my < oldMinY[s] || my > oldMaxY[s]) continue
                if (pointInTriangle(mx, my,
                        triAnchors[s * 6], triAnchors[s * 6 + 1],
                        triAnchors[s * 6 + 2], triAnchors[s * 6 + 3],
                        triAnchors[s * 6 + 4], triAnchors[s * 6 + 5])) {
                    matched = true
                    break
                }
            }
            if (!matched) {
                val nMinX = minOf(ux, vx, wx) - 1e-3f; val nMaxX = maxOf(ux, vx, wx) + 1e-3f
                val nMinY = minOf(uy, vy, wy) - 1e-3f; val nMaxY = maxOf(uy, vy, wy) + 1e-3f
                for (s in 0 until oldTriCount) {
                    val sx = oldCx[s]; val sy = oldCy[s]
                    if (sx < nMinX || sx > nMaxX || sy < nMinY || sy > nMaxY) continue
                    if (pointInTriangle(sx, sy, ux, uy, vx, vy, wx, wy)) {
                        matched = true
                        break
                    }
                }
            }
            if (matched) selected.add(t)
        }
        if (selected.isEmpty()) {
            for (s in 0 until oldTriCount) {
                var best = -1
                var bestD = Float.POSITIVE_INFINITY
                for (t in 0 until newTriCount) {
                    val u = newIndices[t * 3]; val v = newIndices[t * 3 + 1]; val w = newIndices[t * 3 + 2]
                    if (u !in 0 until newVertCount || v !in 0 until newVertCount || w !in 0 until newVertCount) continue
                    val d = hypot(newCx[t] - oldCx[s], newCy[t] - oldCy[s])
                    if (d < bestD) { bestD = d; best = t }
                }
                if (best >= 0) selected.add(best)
            }
        }
        val sorted = selected.sorted()
        val out = IntArray(sorted.size * 3)
        var k = 0
        for (t in sorted) {
            out[k++] = newIndices[t * 3]
            out[k++] = newIndices[t * 3 + 1]
            out[k++] = newIndices[t * 3 + 2]
        }
        return out
    }

    private fun pointInTriangle(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Boolean {
        val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if (abs(denom) < 1e-10f) return false
        val wa = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) / denom
        val wb = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) / denom
        val wc = 1f - wa - wb
        return wa >= -1e-3f && wb >= -1e-3f && wc >= -1e-3f
    }

    /**
     * Returns true iff every point in a `path_put` [command] binds to an existing triangle in [mesh]
     * and (when normalized `rx`/`ry` anchors are present) stays aligned with its anchored rest location.
     */
    fun isPathPutValidForMesh(command: JsonObject, mesh: DrawableMesh): Boolean {
        val points = command["points"] as? JsonArray ?: return false
        if (points.isEmpty()) return false
        val vCount = mesh.vertexCount
        if (vCount <= 0 || mesh.indices.size < 3) return false
        val norm = RigSimulationWeights.normalizedRestPositions(mesh.positions)
        for (elem in points) {
            val obj = elem as? JsonObject ?: return false
            val a = obj["a"]?.jsonPrimitive?.intOrNull ?: return false
            val b = obj["b"]?.jsonPrimitive?.intOrNull ?: return false
            val c = obj["c"]?.jsonPrimitive?.intOrNull ?: return false
            val wa = obj["wa"]?.jsonPrimitive?.floatOrNull ?: return false
            val wb = obj["wb"]?.jsonPrimitive?.floatOrNull ?: return false
            val wc = obj["wc"]?.jsonPrimitive?.floatOrNull ?: return false
            if (a !in 0 until vCount || b !in 0 until vCount || c !in 0 until vCount) return false
            var found = false
            var t = 0
            while (t + 2 < mesh.indices.size) {
                if (mesh.indices[t] == a && mesh.indices[t + 1] == b && mesh.indices[t + 2] == c) {
                    found = true
                    break
                }
                t += 3
            }
            if (!found) return false
            val rx = obj[POINT_ANCHOR_X]?.jsonPrimitive?.floatOrNull
            val ry = obj[POINT_ANCHOR_Y]?.jsonPrimitive?.floatOrNull
            if (rx != null && ry != null && rx.isFinite() && ry.isFinite()) {
                val nx = norm[a * 2] * wa + norm[b * 2] * wb + norm[c * 2] * wc
                val ny = norm[a * 2 + 1] * wa + norm[b * 2 + 1] * wb + norm[c * 2 + 1] * wc
                if (hypot(nx - rx, ny - ry) > ANCHOR_DRIFT_TOLERANCE) return false
            }
        }
        return true
    }

    /**
     * Rebinds an anchored `path_put` [command] onto [mesh] using per-point normalized `rx`/`ry` rest anchors
     * (or optional top-level `rest_anchors`). Returns null when anchor coordinates are absent.
     */
    fun rebindPathPutCommand(command: JsonObject, mesh: DrawableMesh): JsonObject? {
        if (isPathPutValidForMesh(command, mesh)) return command
        val points = command["points"] as? JsonArray ?: return null
        if (points.isEmpty() || mesh.vertexCount <= 0 || mesh.indices.size < 3) return null
        val topAnchors = command["rest_anchors"]?.jsonArray?.takeIf { it.size == points.size * 2 }
        val rebound = ArrayList<JsonObject>(points.size)
        for (i in points.indices) {
            val obj = points[i] as? JsonObject ?: return null
            val rx = obj[POINT_ANCHOR_X]?.jsonPrimitive?.floatOrNull
                ?: topAnchors?.get(i * 2)?.jsonPrimitive?.floatOrNull
                ?: return null
            val ry = obj[POINT_ANCHOR_Y]?.jsonPrimitive?.floatOrNull
                ?: topAnchors?.get(i * 2 + 1)?.jsonPrimitive?.floatOrNull
                ?: return null
            if (!rx.isFinite() || !ry.isFinite()) return null
            val corner = obj["corner"]?.jsonPrimitive?.booleanOrNull ?: false
            val (px, py) = denormalizePoint(rx, ry, mesh.positions)
            val bound = DeformPathTools.bind(mesh.positions, mesh.indices, px, py, corner)
            rebound += buildJsonObject {
                put("a", bound.a); put("b", bound.b); put("c", bound.c)
                put("wa", bound.wa); put("wb", bound.wb); put("wc", bound.wc)
                put("corner", bound.corner)
                put(POINT_ANCHOR_X, round4(rx))
                put(POINT_ANCHOR_Y, round4(ry))
            }
        }
        return JsonObject(command + ("points" to JsonArray(rebound)))
    }

    /** Attaches normalized `rest_positions` anchors for [meshPositions] onto a geometry/keyform [command]. */
    fun attachRestPositions(command: JsonObject, meshPositions: FloatArray): JsonObject {
        if (meshPositions.size < 2 || meshPositions.size % 2 != 0) return command
        val norm = RigSimulationWeights.normalizedRestPositions(meshPositions)
        return JsonObject(command + (REST_POSITIONS_KEY to JsonArray(norm.map { JsonPrimitive(round4(it)) })))
    }

    /** Smooth k-nearest inverse-distance-weighted resampling of interleaved 2D vectors from [srcNorm] onto [dstNorm]. */
    fun resampleVec2Field(values: FloatArray, srcNorm: FloatArray, dstNorm: FloatArray, kNeighbors: Int = 4): FloatArray {
        val srcCount = values.size / 2
        val dstCount = dstNorm.size / 2
        if (srcCount <= 0 || dstCount <= 0 || srcNorm.size != srcCount * 2) return FloatArray(dstCount * 2)
        val k = minOf(kNeighbors, srcCount)
        val bestIdx = IntArray(k)
        val bestD2 = FloatArray(k)
        val out = FloatArray(dstCount * 2)
        for (nv in 0 until dstCount) {
            val tx = dstNorm[nv * 2]; val ty = dstNorm[nv * 2 + 1]
            bestD2.fill(Float.POSITIVE_INFINITY)
            bestIdx.fill(0)
            var exact = -1
            for (s in 0 until srcCount) {
                val dx = srcNorm[s * 2] - tx
                val dy = srcNorm[s * 2 + 1] - ty
                val d2 = dx * dx + dy * dy
                if (d2 <= 1e-8f) {
                    exact = s
                    break
                }
                if (d2 < bestD2[k - 1]) {
                    var pos = k - 1
                    while (pos > 0 && d2 < bestD2[pos - 1]) {
                        bestD2[pos] = bestD2[pos - 1]
                        bestIdx[pos] = bestIdx[pos - 1]
                        pos--
                    }
                    bestD2[pos] = d2
                    bestIdx[pos] = s
                }
            }
            if (exact >= 0) {
                out[nv * 2] = values[exact * 2]
                out[nv * 2 + 1] = values[exact * 2 + 1]
            } else {
                var sumW = 0.0
                var sumX = 0.0
                var sumY = 0.0
                for (j in 0 until k) {
                    val w = 1.0 / (bestD2[j].toDouble() + 1e-8)
                    val s = bestIdx[j]
                    sumW += w
                    sumX += w * values[s * 2]
                    sumY += w * values[s * 2 + 1]
                }
                out[nv * 2] = (sumX / sumW).toFloat()
                out[nv * 2 + 1] = (sumY / sumW).toFloat()
            }
        }
        return out
    }

    private fun resampleVec2WithTransition(values: FloatArray, srcNorm: FloatArray?, tr: MeshTransition): FloatArray {
        if (tr.newCount <= 0) return FloatArray(0)
        if (values.size == tr.oldCount * 2 && tr.sources.size == tr.newCount) {
            return FloatArray(tr.newCount * 2) { idx ->
                val c = idx % 2
                when (val s = tr.sources[idx / 2]) {
                    is VertexSource.FromOld -> values[s.oldIndex * 2 + c]
                    is VertexSource.BarycentricOf -> values[s.oldA * 2 + c] * s.wa +
                        values[s.oldB * 2 + c] * s.wb + values[s.oldC * 2 + c] * s.wc
                    is VertexSource.LerpOf -> values[s.oldA * 2 + c] * (1f - s.t) + values[s.oldB * 2 + c] * s.t
                    is VertexSource.AverageOf -> if (s.oldIndices.isEmpty()) 0f else s.oldIndices.sumOf { values[it * 2 + c].toDouble() }.toFloat() / s.oldIndices.size
                    is VertexSource.WeightedOf -> s.indices.indices.sumOf { k -> (values[s.indices[k] * 2 + c] * s.weights[k]).toDouble() }.toFloat()
                }
            }
        }
        if (srcNorm != null && srcNorm.size == values.size && values.isNotEmpty()) {
            return resampleVec2Field(values, srcNorm, tr.newNorm)
        }
        return if (values.size == tr.newCount * 2) values else FloatArray(tr.newCount * 2) { values.getOrElse(it) { 0f } }
    }

    private fun applySparseAnchoredDeltas(
        movedDeltas: FloatArray,
        movedAnchors: FloatArray,
        dstNorm: FloatArray,
    ): FloatArray {
        val dstCount = dstNorm.size / 2
        val movedCount = movedDeltas.size / 2
        val out = FloatArray(dstCount * 2)
        if (dstCount <= 0 || movedCount <= 0 || movedAnchors.size != movedCount * 2) return out
        val hits = IntArray(dstCount)
        for (k in 0 until movedCount) {
            val ax = movedAnchors[k * 2]; val ay = movedAnchors[k * 2 + 1]
            if (!ax.isFinite() || !ay.isFinite()) continue
            var best = 0
            var bestD = Float.POSITIVE_INFINITY
            for (nv in 0 until dstCount) {
                val d = hypot(dstNorm[nv * 2] - ax, dstNorm[nv * 2 + 1] - ay)
                if (d < bestD) { bestD = d; best = nv }
            }
            out[best * 2] += movedDeltas[k * 2]
            out[best * 2 + 1] += movedDeltas[k * 2 + 1]
            hits[best] += 1
        }
        for (nv in 0 until dstCount) {
            val h = hits[nv]
            if (h > 1) {
                out[nv * 2] /= h.toFloat()
                out[nv * 2 + 1] /= h.toFloat()
            }
        }
        return out
    }

    /**
     * Resolves points for an unbaselined `canvas_geometry` command on an ArtMesh.
     * When the topology matches, delegates directly to [CanvasGeometryJournal.points]; when topology
     * changed and optional `rest_positions` anchors exist, smoothly resamples deltas onto [mesh].
     */
    fun resolveCanvasGeometryPoints(command: JsonObject, basePoints: FloatArray, mesh: DrawableMesh?): FloatArray {
        if (command["mesh_baseline"] != null || mesh == null) {
            return CanvasGeometryJournal.points(command, basePoints)
        }
        val kind = command["kind"]?.jsonPrimitive?.contentOrNull
        if (kind in setOf("warp", "rotation")) {
            return CanvasGeometryJournal.points(command, basePoints)
        }
        val expectedSize = CanvasGeometryJournal.size(command)
        if (expectedSize == basePoints.size) {
            return CanvasGeometryJournal.points(command, basePoints)
        }
        val restArr = command[REST_POSITIONS_KEY] as? JsonArray
            ?: return CanvasGeometryJournal.points(command, basePoints)
        val srcNorm = FloatArray(restArr.size) { restArr[it].jsonPrimitive.float }
        if (srcNorm.isEmpty() || srcNorm.size % 2 != 0 || !srcNorm.all(Float::isFinite)) {
            return CanvasGeometryJournal.points(command, basePoints)
        }
        val dstNorm = RigSimulationWeights.normalizedRestPositions(mesh.positions)
        if (dstNorm.size != basePoints.size) {
            return CanvasGeometryJournal.points(command, basePoints)
        }
        val resampledDeltas: FloatArray = if (CanvasGeometryJournal.isEncoded(command)) {
            val n = command["n"]?.jsonPrimitive?.intOrNull ?: return CanvasGeometryJournal.points(command, basePoints)
            val q = command["q"]?.jsonPrimitive?.intOrNull ?: return CanvasGeometryJournal.points(command, basePoints)
            val step = Math.scalb(1f, q)
            val dArr = command["d"]?.jsonArray?.map { it.jsonPrimitive.long } ?: return CanvasGeometryJournal.points(command, basePoints)
            val iArr = command["i"]?.jsonArray?.map { it.jsonPrimitive.int }
            when {
                iArr == null && dArr.size == n && srcNorm.size == n -> {
                    val oldDeltas = FloatArray(n) { dArr[it] * step }
                    resampleVec2Field(oldDeltas, srcNorm, dstNorm)
                }
                iArr != null && dArr.size == iArr.size * 2 && srcNorm.size == n -> {
                    val oldDeltas = FloatArray(n)
                    for ((k, v) in iArr.withIndex()) {
                        if (v in 0 until n / 2) {
                            oldDeltas[v * 2] = dArr[k * 2] * step
                            oldDeltas[v * 2 + 1] = dArr[k * 2 + 1] * step
                        }
                    }
                    resampleVec2Field(oldDeltas, srcNorm, dstNorm)
                }
                iArr != null && dArr.size == iArr.size * 2 && srcNorm.size == iArr.size * 2 -> {
                    val movedDeltas = FloatArray(dArr.size) { dArr[it] * step }
                    applySparseAnchoredDeltas(movedDeltas, srcNorm, dstNorm)
                }
                else -> return CanvasGeometryJournal.points(command, basePoints)
            }
        } else {
            val rawPoints = command["points"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray()
                ?: return CanvasGeometryJournal.points(command, basePoints)
            if (rawPoints.size != srcNorm.size) return CanvasGeometryJournal.points(command, basePoints)
            val oldDeltas = FloatArray(rawPoints.size)
            for (v in 0 until rawPoints.size / 2) {
                val (rx, ry) = denormalizePoint(srcNorm[v * 2], srcNorm[v * 2 + 1], mesh.positions)
                oldDeltas[v * 2] = rawPoints[v * 2] - rx
                oldDeltas[v * 2 + 1] = rawPoints[v * 2 + 1] - ry
            }
            resampleVec2Field(oldDeltas, srcNorm, dstNorm)
        }
        return FloatArray(basePoints.size) { basePoints[it] + resampledDeltas[it] }
    }

    /**
     * Resamples an unbaselined `"set"` command's `geometry.positionDeltas` onto [mesh] when the size
     * mismatches and normalized `rest_positions` anchors are present; returns null otherwise.
     */
    fun resampleSetCommandForMesh(command: JsonObject, mesh: DrawableMesh): JsonObject? {
        val geometry = command["geometry"] as? JsonObject ?: return null
        val deltasArr = geometry["positionDeltas"] as? JsonArray ?: return null
        if (deltasArr.size == mesh.positions.size) return null
        val restArr = (command[REST_POSITIONS_KEY] ?: geometry[REST_POSITIONS_KEY]) as? JsonArray ?: return null
        if (restArr.size != deltasArr.size || deltasArr.isEmpty() || deltasArr.size % 2 != 0) return null
        val oldDeltas = FloatArray(deltasArr.size) { deltasArr[it].jsonPrimitive.float }
        val srcNorm = FloatArray(restArr.size) { restArr[it].jsonPrimitive.float }
        if (!oldDeltas.all(Float::isFinite) || !srcNorm.all(Float::isFinite)) return null
        val dstNorm = RigSimulationWeights.normalizedRestPositions(mesh.positions)
        val resampled = resampleVec2Field(oldDeltas, srcNorm, dstNorm)
        val nextGeo = JsonObject(geometry + ("positionDeltas" to JsonArray(resampled.map(::JsonPrimitive))))
        return JsonObject(
            command +
                ("geometry" to nextGeo) +
                (REST_POSITIONS_KEY to JsonArray(dstNorm.map { JsonPrimitive(round4(it)) })),
        )
    }

    private fun resampleKeyformSetEdit(edit: RigKeyformSetEdit, transitions: Map<String, MeshTransition>): RigKeyformSetEdit {
        if (edit.target.kind != RigTargetKind.ART_MESH) return edit
        val deltas = edit.geometry?.positionDeltas ?: return edit
        val tr = lookupTransition(transitions, edit.target.id) ?: return edit
        if (deltas.size != tr.oldCount * 2) return edit
        val resampled = resampleVec2WithTransition(deltas.toFloatArray(), null, tr)
        return edit.copy(geometry = edit.geometry.copy(positionDeltas = resampled.toList()))
    }

    private fun resolveOldVertexCanvas(index: Int, anchorX: Float?, anchorY: Float?, tr: MeshTransition): Pair<Float, Float> {
        return if (index in 0 until tr.oldCount) {
            tr.oldCanvasPositions[index * 2] to tr.oldCanvasPositions[index * 2 + 1]
        } else if (anchorX != null && anchorY != null) {
            denormalizePoint(anchorX, anchorY, tr.newCanvasPositions)
        } else if (tr.oldCount > 0) {
            val clamped = index.coerceIn(0, tr.oldCount - 1)
            tr.oldCanvasPositions[clamped * 2] to tr.oldCanvasPositions[clamped * 2 + 1]
        } else {
            0f to 0f
        }
    }

    private fun nearestNewVertex(canvasX: Float, canvasY: Float, tr: MeshTransition): Int {
        var best = 0
        var bestD2 = Float.POSITIVE_INFINITY
        for (i in 0 until tr.newCount) {
            val dx = tr.newCanvasPositions[i * 2] - canvasX
            val dy = tr.newCanvasPositions[i * 2 + 1] - canvasY
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                best = i
            }
        }
        return best
    }

    private fun resampleRigCollider(col: RigCollider, tr: MeshTransition): RigCollider {
        if (tr.newCount <= 0) return col
        val (oldAx, oldAy) = resolveOldVertexCanvas(col.vertexA, col.anchorAX, col.anchorAY, tr)
        val (oldBx, oldBy) = resolveOldVertexCanvas(col.vertexB, col.anchorBX, col.anchorBY, tr)
        val newA = nearestNewVertex(oldAx, oldAy, tr)
        val newB = if (!col.capsule && col.vertexA == col.vertexB && col.anchorBX == col.anchorAX && col.anchorBY == col.anchorAY) {
            newA
        } else {
            nearestNewVertex(oldBx, oldBy, tr)
        }
        val dxA = oldAx - tr.newCanvasPositions[newA * 2]
        val dyA = oldAy - tr.newCanvasPositions[newA * 2 + 1]
        val dxB = oldBx - tr.newCanvasPositions[newB * 2]
        val dyB = oldBy - tr.newCanvasPositions[newB * 2 + 1]
        // RigCollider offsets (ax, ay, bx, by) are in canvas space (Y-down).
        return col.copy(
            vertexA = newA,
            vertexB = newB,
            ax = col.ax + dxA,
            ay = col.ay + dyA,
            bx = col.bx + dxB,
            by = col.by + dyB,
            anchorAX = tr.newNorm[newA * 2],
            anchorAY = tr.newNorm[newA * 2 + 1],
            anchorBX = tr.newNorm[newB * 2],
            anchorBY = tr.newNorm[newB * 2 + 1],
        )
    }

    private fun resampleSimCollider(col: SimCollider, tr: MeshTransition): SimCollider {
        if (tr.newCount <= 0) return col
        val (oldAx, oldAy) = resolveOldVertexCanvas(col.a, col.anchorAX, col.anchorAY, tr)
        val (oldBx, oldBy) = resolveOldVertexCanvas(col.b, col.anchorBX, col.anchorBY, tr)
        val newA = nearestNewVertex(oldAx, oldAy, tr)
        val newB = if (!col.isCapsule && col.a == col.b) newA else nearestNewVertex(oldBx, oldBy, tr)
        val dxA = oldAx - tr.newCanvasPositions[newA * 2]
        val dyA = oldAy - tr.newCanvasPositions[newA * 2 + 1]
        val dxB = oldBx - tr.newCanvasPositions[newB * 2]
        val dyB = oldBy - tr.newCanvasPositions[newB * 2 + 1]
        // SimCollider offsets (offsetAX, offsetAY, offsetBX, offsetBY) are in world space (Y-up: worldY = -canvasY).
        return col.copy(
            a = newA,
            b = newB,
            offsetAX = col.offsetAX + dxA,
            offsetAY = col.offsetAY - dyA,
            offsetBX = col.offsetBX + dxB,
            offsetBY = col.offsetBY - dyB,
            anchorAX = tr.newNorm[newA * 2],
            anchorAY = tr.newNorm[newA * 2 + 1],
            anchorBX = tr.newNorm[newB * 2],
            anchorBY = tr.newNorm[newB * 2 + 1],
        )
    }

    private fun resampleSimWall(wall: SimWallCollider, tr: MeshTransition): SimWallCollider {
        if (wall.mesh == null || tr.newCount <= 0) return wall
        val (oldVx, oldVy) = resolveOldVertexCanvas(wall.vertex, wall.anchorX, wall.anchorY, tr)
        val newV = nearestNewVertex(oldVx, oldVy, tr)
        val dx = oldVx - tr.newCanvasPositions[newV * 2]
        val dy = oldVy - tr.newCanvasPositions[newV * 2 + 1]
        // SimWallCollider points are local offsets in world space (Y-up) relative to vertex.
        val shiftedPoints = List(wall.points.size) { idx ->
            if (idx % 2 == 0) wall.points[idx] + dx else wall.points[idx] - dy
        }
        return wall.copy(
            vertex = newV,
            points = shiftedPoints,
            anchorX = tr.newNorm[newV * 2],
            anchorY = tr.newNorm[newV * 2 + 1],
        )
    }

    private fun resampleRigMeshCollider(mc: RigMeshCollider, tr: MeshTransition): RigMeshCollider {
        if (mc.openEdges.isEmpty() && mc.openEdgeAnchors.isEmpty()) return mc
        val newBoundary = boundaryEdges(tr.newIndices)
        val newEdgeCount = newBoundary.size / 2
        if (newEdgeCount <= 0 || tr.newCount <= 0) return mc.copy(openEdges = emptyList(), openEdgeAnchors = emptyList())

        val sourceAnchors = if (mc.openEdgeAnchors.size >= 4 && mc.openEdgeAnchors.size % 4 == 0) {
            mc.openEdgeAnchors
        } else {
            captureOpenEdgeAnchors(mc.openEdges, tr.oldCanvasPositions, tr.oldIndices)
        }
        if (sourceAnchors.isEmpty()) return mc.copy(openEdges = emptyList(), openEdgeAnchors = emptyList())

        val matched = LinkedHashSet<Int>()
        val segCount = sourceAnchors.size / 4
        for (s in 0 until segCount) {
            val sx0 = sourceAnchors[s * 4]; val sy0 = sourceAnchors[s * 4 + 1]
            val sx1 = sourceAnchors[s * 4 + 2]; val sy1 = sourceAnchors[s * 4 + 3]
            val sLen = hypot(sx1 - sx0, sy1 - sy0)
            val tol = (sLen * 0.35f).coerceIn(0.03f, 0.15f)
            var bestEdge = -1
            var bestDist = Float.POSITIVE_INFINITY
            for (e in 0 until newEdgeCount) {
                val u = newBoundary[e * 2]; val v = newBoundary[e * 2 + 1]
                val mx = 0.5f * (tr.newNorm[u * 2] + tr.newNorm[v * 2])
                val my = 0.5f * (tr.newNorm[u * 2 + 1] + tr.newNorm[v * 2 + 1])
                val dist = pointToSegmentDist(mx, my, sx0, sy0, sx1, sy1)
                if (dist < bestDist) {
                    bestDist = dist
                    bestEdge = e
                }
                if (dist <= tol) {
                    matched.add(e)
                }
            }
            if (bestEdge >= 0 && bestDist <= 0.25f) matched.add(bestEdge)
        }
        val sortedOpen = matched.sorted()
        val refreshedAnchors = captureOpenEdgeAnchors(sortedOpen, tr.newCanvasPositions, tr.newIndices)
        return mc.copy(openEdges = sortedOpen, openEdgeAnchors = refreshedAnchors)
    }

    private fun pointToSegmentDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        if (len2 <= 1e-8f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun resampleCollisionPaint(paint: SimMeshCollisionPaint, tr: MeshTransition): SimMeshCollisionPaint {
        if (tr.newCount <= 0 || paint.vertices.isEmpty()) return SimMeshCollisionPaint(paint.mesh, emptyList())
        val byOldIdx = HashMap<Int, CollisionVertexPaint>(paint.vertices.size)
        val anchoredSources = ArrayList<CollisionVertexPaint>(paint.vertices.size)
        for (vp in paint.vertices) {
            if (vp.vertex in 0 until tr.oldCount) {
                val withAnchor = if (vp.rx != null && vp.ry != null) vp
                else vp.copy(rx = tr.oldNorm[vp.vertex * 2], ry = tr.oldNorm[vp.vertex * 2 + 1])
                byOldIdx[vp.vertex] = withAnchor
                anchoredSources += withAnchor
            } else if (vp.rx != null && vp.ry != null) {
                anchoredSources += vp
            }
        }
        if (anchoredSources.isEmpty()) return SimMeshCollisionPaint(paint.mesh, emptyList())

        val resultByNewVertex = LinkedHashMap<Int, CollisionVertexPaint>()
        val srcs = tr.sources
        if (byOldIdx.isNotEmpty() && srcs.size == tr.newCount) {
            for (nv in 0 until tr.newCount) {
                when (val s = srcs[nv]) {
                    is VertexSource.FromOld -> byOldIdx[s.oldIndex]?.let { p ->
                        resultByNewVertex[nv] = p.copy(vertex = nv, rx = tr.newNorm[nv * 2], ry = tr.newNorm[nv * 2 + 1]).normalized()
                    }
                    is VertexSource.BarycentricOf -> {
                        val pa = byOldIdx[s.oldA]; val pb = byOldIdx[s.oldB]; val pc = byOldIdx[s.oldC]
                        val blendedWeight = (pa?.weight ?: 0f) * s.wa + (pb?.weight ?: 0f) * s.wb + (pc?.weight ?: 0f) * s.wc
                        if (blendedWeight >= 0.2f) {
                            val dirX = (pa?.dirX ?: 0f) * s.wa + (pb?.dirX ?: 0f) * s.wb + (pc?.dirX ?: 0f) * s.wc
                            val dirY = (pa?.dirY ?: 0f) * s.wa + (pb?.dirY ?: 0f) * s.wb + (pc?.dirY ?: 0f) * s.wc
                            val anyDirected = listOfNotNull(pa, pb, pc).any { it.kind == CollisionVertexKind.DIRECTED }
                            val kind = if (anyDirected && hypot(dirX, dirY) > 1e-4f) CollisionVertexKind.DIRECTED else CollisionVertexKind.SOLID
                            resultByNewVertex[nv] = CollisionVertexPaint(
                                vertex = nv,
                                kind = kind,
                                weight = blendedWeight.coerceIn(0.05f, 1f),
                                dirX = dirX,
                                dirY = dirY,
                                rx = tr.newNorm[nv * 2],
                                ry = tr.newNorm[nv * 2 + 1],
                            ).normalized()
                        }
                    }
                    else -> Unit
                }
            }
        }
        // Ensure sparse painted corners/tips or anchor-only records always map onto their closest new vertex.
        for (src in anchoredSources) {
            val sx = src.rx ?: continue
            val sy = src.ry ?: continue
            var best = 0
            var bestD = Float.POSITIVE_INFINITY
            for (nv in 0 until tr.newCount) {
                val d = hypot(tr.newNorm[nv * 2] - sx, tr.newNorm[nv * 2 + 1] - sy)
                if (d < bestD) { bestD = d; best = nv }
            }
            if (best !in resultByNewVertex && bestD <= 0.25f) {
                resultByNewVertex[best] = src.copy(vertex = best, rx = tr.newNorm[best * 2], ry = tr.newNorm[best * 2 + 1]).normalized()
            }
        }
        return SimMeshCollisionPaint(paint.mesh, resultByNewVertex.values.filter { it.kind != CollisionVertexKind.NONE }.sortedBy { it.vertex })
    }

    private fun resampleScalarArray(values: FloatArray, srcNorm: FloatArray?, tr: MeshTransition): FloatArray {
        if (tr.newCount <= 0) return FloatArray(0)
        if (values.size == tr.oldCount && tr.sources.size == tr.newCount) {
            return FloatArray(tr.newCount) { nv ->
                val raw = when (val s = tr.sources[nv]) {
                    is VertexSource.FromOld -> values.getOrElse(s.oldIndex) { 0f }
                    is VertexSource.BarycentricOf -> values.getOrElse(s.oldA) { 0f } * s.wa +
                        values.getOrElse(s.oldB) { 0f } * s.wb + values.getOrElse(s.oldC) { 0f } * s.wc
                    is VertexSource.LerpOf -> values.getOrElse(s.oldA) { 0f } * (1f - s.t) + values.getOrElse(s.oldB) { 0f } * s.t
                    is VertexSource.AverageOf -> if (s.oldIndices.isEmpty()) 0f else s.oldIndices.sumOf { values.getOrElse(it) { 0f }.toDouble() }.toFloat() / s.oldIndices.size
                    is VertexSource.WeightedOf -> s.indices.indices.sumOf { k -> (values.getOrElse(s.indices[k]) { 0f } * s.weights[k]).toDouble() }.toFloat()
                }
                raw.coerceIn(0f, 1f)
            }
        }
        if (srcNorm != null && srcNorm.size == values.size * 2 && values.isNotEmpty()) {
            return FloatArray(tr.newCount) { nv ->
                val tx = tr.newNorm[nv * 2]; val ty = tr.newNorm[nv * 2 + 1]
                var best = 0; var bestD = Float.POSITIVE_INFINITY
                for (i in values.indices) {
                    val d = hypot(srcNorm[i * 2] - tx, srcNorm[i * 2 + 1] - ty)
                    if (d < bestD) { bestD = d; best = i }
                }
                values[best].coerceIn(0f, 1f)
            }
        }
        return if (values.size == tr.newCount) values else FloatArray(tr.newCount) { values.getOrElse(it) { 0f } }
    }

    private fun resampleSimBake(bake: SimBakeResult, transitions: Map<String, MeshTransition>): SimBakeResult {
        val relevant = transitions.filterKeys { meshId -> meshId in bake.vertexCounts }
        if (relevant.isEmpty()) return bake
        fun migrateAxis(axis: SimBakedAxis): SimBakedAxis {
            var nextOffsets = axis.offsets
            for ((meshId, tr) in relevant) {
                val per = nextOffsets[meshId] ?: continue
                if (per.any { it.size != tr.oldCount * 2 } || tr.sources.size != tr.newCount) continue
                val migratedForms = per.map { values ->
                    FloatArray(tr.newCount * 2) { idx ->
                        val c = idx % 2
                        when (val s = tr.sources[idx / 2]) {
                            is VertexSource.FromOld -> values[s.oldIndex * 2 + c]
                            is VertexSource.BarycentricOf -> values[s.oldA * 2 + c] * s.wa +
                                values[s.oldB * 2 + c] * s.wb + values[s.oldC * 2 + c] * s.wc
                            is VertexSource.LerpOf -> values[s.oldA * 2 + c] * (1f - s.t) + values[s.oldB * 2 + c] * s.t
                            is VertexSource.AverageOf -> if (s.oldIndices.isEmpty()) 0f else s.oldIndices.sumOf { values[it * 2 + c].toDouble() }.toFloat() / s.oldIndices.size
                            is VertexSource.WeightedOf -> s.indices.indices.sumOf { k -> (values[s.indices[k] * 2 + c] * s.weights[k]).toDouble() }.toFloat()
                        }
                    }
                }
                nextOffsets = nextOffsets + (meshId to migratedForms)
            }
            return if (nextOffsets === axis.offsets) axis else axis.withMeshOffsets(nextOffsets)
        }
        val nextCounts = bake.vertexCounts.toMutableMap()
        for ((meshId, tr) in relevant) {
            if (nextCounts[meshId] == tr.oldCount) nextCounts[meshId] = tr.newCount
        }
        return SimBakeResult.fromJson(
            bake.withGeometry(
                nextCounts,
                bake.statics.map(::migrateAxis),
                bake.modes.map { it.withAxis(migrateAxis(it.axis)) },
            ).toJson()
        )
    }

    fun resampleSimEdit(sim: RigSimEdit, transitions: Map<String, MeshTransition>, migrateBakes: Boolean = true): RigSimEdit {
        val nextColliders = if (sim.colliders.none { it.mesh in transitions }) sim.colliders
        else sim.colliders.map { c -> transitions[c.mesh]?.let { resampleSimCollider(c, it) } ?: c }

        val nextWalls = if (sim.walls.none { it.mesh in transitions }) sim.walls
        else sim.walls.map { w -> w.mesh?.let { transitions[it] }?.let { resampleSimWall(w, it) } ?: w }

        val nextPaint = if (sim.collisionPaint.none { it.mesh in transitions }) sim.collisionPaint
        else sim.collisionPaint.map { p -> transitions[p.mesh]?.let { resampleCollisionPaint(p, it) } ?: p }

        val nextBake = if (!migrateBakes) sim.bake else sim.bake?.let { resampleSimBake(it, transitions) }

        return if (nextColliders === sim.colliders && nextWalls === sim.walls && nextPaint === sim.collisionPaint && nextBake === sim.bake) sim
        else sim.copy(colliders = nextColliders, walls = nextWalls, collisionPaint = nextPaint, bake = nextBake)
    }

    private fun resampleModifierStack(
        stack: RigModifierStack,
        transitions: Map<String, MeshTransition>,
        migrateBakes: Boolean,
    ): RigModifierStack {
        val nextPending = if (stack.pendingWeightEdits.values.flatten().none { it.mesh in transitions }) stack.pendingWeightEdits
        else stack.pendingWeightEdits.mapValues { (_, items) ->
            items.map { item ->
                val tr = transitions[item.mesh] ?: return@map item
                if (item.weights.isEmpty()) return@map item
                val srcNorm = item.restPositions.takeIf { it.size == item.weights.size * 2 }?.toFloatArray()
                val resampled = resampleScalarArray(item.weights.toFloatArray(), srcNorm, tr)
                item.copy(weights = resampled.toList(), restPositions = tr.newNorm.toList())
            }
        }

        val nextInstances = stack.instances.map { instance ->
            if (instance.type != "simulation" || instance.id in stack.appliedNodes) return@map instance
            val nextCfg = resampleSimulationConfigJson(instance.config, transitions, migrateBakes)
            if (nextCfg === instance.config) instance else instance.copy(config = nextCfg)
        }

        return if (nextPending === stack.pendingWeightEdits && nextInstances == stack.instances) stack
        else stack.copy(instances = nextInstances, pendingWeightEdits = nextPending)
    }

    private fun resampleSimulationConfigJson(
        config: JsonObject,
        transitions: Map<String, MeshTransition>,
        migrateBakes: Boolean,
    ): JsonObject {
        val parsed = runCatching { RigSimEdit.fromJson(config) }.getOrNull()
        val updatedSim = parsed?.let { resampleSimEdit(it, transitions, migrateBakes) }
        val autoWeights = config["automatic_weights"] as? JsonArray
        val updatedAutoWeights = autoWeights?.let { arr ->
            var changed = false
            val mapped = arr.map { el ->
                val obj = el as? JsonObject ?: return@map el
                val target = obj["target"]?.jsonPrimitive?.contentOrNull?.removePrefix("mesh:") ?: return@map el
                val tr = transitions[target] ?: return@map el
                val stored = obj["weights"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray() ?: return@map el
                val restJson = obj[RigSimulationWeights.REST_POSITIONS_KEY]?.jsonArray
                val srcNorm = restJson?.takeIf { it.size == stored.size * 2 }?.let { FloatArray(it.size) { i -> it[i].jsonPrimitive.float } }
                val resampled = resampleScalarArray(stored, srcNorm, tr)
                changed = true
                JsonObject(
                    obj + ("weights" to JsonArray(resampled.map { JsonPrimitive(round4(it)) })) +
                        (RigSimulationWeights.REST_POSITIONS_KEY to JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) }))
                )
            }
            if (changed) JsonArray(mapped) else null
        }

        if ((updatedSim == null || updatedSim === parsed) && updatedAutoWeights == null) return config
        val merged = (updatedSim?.toJson() ?: config).toMutableMap()
        // Preserve auxiliary config keys (such as automatic_weights) that RigSimEdit.toJson omits.
        for ((k, v) in config) {
            if (k !in merged) merged[k] = v
        }
        if (updatedAutoWeights != null) {
            merged["automatic_weights"] = updatedAutoWeights
        }
        return JsonObject(merged)
    }

    private fun resampleJournalEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        return when (entry["op"]?.jsonPrimitive?.contentOrNull) {
            VertexGroupJournal.PUT -> {
                val target = entry["target"]?.jsonPrimitive?.contentOrNull?.removePrefix("mesh:") ?: return entry
                val tr = lookupTransition(transitions, target) ?: return entry
                val stored = entry["weights"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray() ?: return entry
                val restJson = entry[VertexGroupJournal.REST_POSITIONS_KEY]?.jsonArray
                val srcNorm = restJson?.takeIf { it.size == stored.size * 2 }?.let { FloatArray(it.size) { i -> it[i].jsonPrimitive.float } }
                val resampled = resampleScalarArray(stored, srcNorm, tr)
                JsonObject(
                    entry + ("weights" to JsonArray(resampled.map { JsonPrimitive(round4(it)) })) +
                        (VertexGroupJournal.REST_POSITIONS_KEY to JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) }))
                )
            }
            DeformInfluenceJournal.OP_PUT -> {
                val meshId = entry["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return entry
                val tr = lookupTransition(transitions, meshId) ?: return entry
                val stored = entry["weights"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray() ?: return entry
                val rawIndices = entry["vertex_indices"]?.jsonArray?.map { it.jsonPrimitive.int }?.toIntArray() ?: IntArray(0)
                val denseOld = if (rawIndices.isEmpty()) stored else {
                    val d = FloatArray(tr.oldCount)
                    for (k in rawIndices.indices) {
                        val idx = rawIndices[k]
                        if (idx in 0 until tr.oldCount && k < stored.size) d[idx] = stored[k]
                    }
                    d
                }
                val restJson = entry[REST_POSITIONS_KEY]?.jsonArray
                val srcNorm = if (rawIndices.isEmpty()) {
                    restJson?.takeIf { it.size == stored.size * 2 }?.let { FloatArray(it.size) { i -> it[i].jsonPrimitive.float } }
                } else null
                val resampled = resampleScalarArray(denseOld, srcNorm, tr)
                val updated = entry.toMutableMap()
                updated.remove("vertex_indices")
                updated["weights"] = JsonArray(resampled.map { JsonPrimitive(round4(it)) })
                updated[REST_POSITIONS_KEY] = JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) })
                JsonObject(updated)
            }
            "path_put" -> resamplePathPutEntry(entry, transitions)
            "canvas_glue_edit" -> resampleGlueEditEntry(entry, transitions)
            DeformInfluenceJournal.SLICE_PUT -> resampleSurfaceSliceEntry(entry, transitions)
            "canvas_geometry" -> resampleCanvasGeometryEntry(entry, transitions)
            "set" -> resampleSetEntry(entry, transitions)
            else -> entry
        }
    }

    private fun resamplePathPutEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        val meshId = entry["target"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("mesh:") }?.removePrefix("mesh:")
            ?: entry["drawable_id"]?.jsonPrimitive?.contentOrNull
            ?: return entry
        val tr = lookupTransition(transitions, meshId) ?: return entry
        if (tr.newCount <= 0 || tr.newIndices.size < 3) return entry
        val points = entry["points"] as? JsonArray ?: return entry
        if (points.isEmpty()) return entry
        val topAnchors = entry["rest_anchors"]?.jsonArray?.takeIf { it.size == points.size * 2 }
        val resampled = ArrayList<JsonObject>(points.size)
        for (i in points.indices) {
            val obj = points[i] as? JsonObject ?: return entry
            val a = obj["a"]?.jsonPrimitive?.intOrNull
            val b = obj["b"]?.jsonPrimitive?.intOrNull
            val c = obj["c"]?.jsonPrimitive?.intOrNull
            val wa = obj["wa"]?.jsonPrimitive?.floatOrNull
            val wb = obj["wb"]?.jsonPrimitive?.floatOrNull
            val wc = obj["wc"]?.jsonPrimitive?.floatOrNull
            val corner = obj["corner"]?.jsonPrimitive?.booleanOrNull ?: false
            val storedRx = obj[POINT_ANCHOR_X]?.jsonPrimitive?.floatOrNull
                ?: topAnchors?.get(i * 2)?.jsonPrimitive?.floatOrNull
            val storedRy = obj[POINT_ANCHOR_Y]?.jsonPrimitive?.floatOrNull
                ?: topAnchors?.get(i * 2 + 1)?.jsonPrimitive?.floatOrNull
            val (px, py, anchorPair) = if (a != null && b != null && c != null && wa != null && wb != null && wc != null &&
                a in 0 until tr.oldCount && b in 0 until tr.oldCount && c in 0 until tr.oldCount) {
                val x = tr.oldCanvasPositions[a * 2] * wa + tr.oldCanvasPositions[b * 2] * wb + tr.oldCanvasPositions[c * 2] * wc
                val y = tr.oldCanvasPositions[a * 2 + 1] * wa + tr.oldCanvasPositions[b * 2 + 1] * wb + tr.oldCanvasPositions[c * 2 + 1] * wc
                Triple(x, y, normalizePoint(x, y, tr.newCanvasPositions))
            } else if (storedRx != null && storedRy != null && storedRx.isFinite() && storedRy.isFinite()) {
                val (x, y) = denormalizePoint(storedRx, storedRy, tr.newCanvasPositions)
                Triple(x, y, storedRx to storedRy)
            } else {
                return entry
            }
            val bound = DeformPathTools.bind(tr.newCanvasPositions, tr.newIndices, px, py, corner)
            resampled += buildJsonObject {
                put("a", bound.a); put("b", bound.b); put("c", bound.c)
                put("wa", bound.wa); put("wb", bound.wb); put("wc", bound.wc)
                put("corner", bound.corner)
                put(POINT_ANCHOR_X, round4(anchorPair.first))
                put(POINT_ANCHOR_Y, round4(anchorPair.second))
            }
        }
        return JsonObject(entry + ("points" to JsonArray(resampled)))
    }

    private fun resampleGlueEditEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        val meshA = entry["mesh_a"]?.jsonPrimitive?.contentOrNull
        val meshB = entry["mesh_b"]?.jsonPrimitive?.contentOrNull
        val trA = meshA?.let { lookupTransition(transitions, it) }
        val trB = meshB?.let { lookupTransition(transitions, it) }
        if (trA == null && trB == null) return entry

        fun resampleSide(hitsKey: String, anchorsKey: String, tr: MeshTransition): Pair<List<Int>, FloatArray> {
            val rawHits = entry[hitsKey]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty()
            if (rawHits.isEmpty() || tr.newCount <= 0) return emptyList<Int>() to FloatArray(0)
            val storedAnchors = entry[anchorsKey]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()
            val mapped = LinkedHashSet<Int>(rawHits.size)
            for (k in rawHits.indices) {
                val oldIdx = rawHits[k]
                val (cx, cy) = when {
                    oldIdx in 0 until tr.oldCount ->
                        tr.oldCanvasPositions[oldIdx * 2] to tr.oldCanvasPositions[oldIdx * 2 + 1]
                    storedAnchors != null && k * 2 + 1 < storedAnchors.size ->
                        denormalizePoint(storedAnchors[k * 2], storedAnchors[k * 2 + 1], tr.newCanvasPositions)
                    else -> continue
                }
                mapped.add(nearestNewVertex(cx, cy, tr))
            }
            val sorted = mapped.sorted()
            return sorted to captureVertexAnchors(sorted, tr.newCanvasPositions)
        }

        val updated = entry.toMutableMap()
        if (trA != null && "hits_a" in entry) {
            val (nextHits, nextAnchors) = resampleSide("hits_a", HITS_A_ANCHORS_KEY, trA)
            updated["hits_a"] = JsonArray(nextHits.map(::JsonPrimitive))
            if (nextAnchors.isNotEmpty()) {
                updated[HITS_A_ANCHORS_KEY] = JsonArray(nextAnchors.map(::JsonPrimitive))
            } else {
                updated.remove(HITS_A_ANCHORS_KEY)
            }
        }
        if (trB != null && "hits_b" in entry) {
            val (nextHits, nextAnchors) = resampleSide("hits_b", HITS_B_ANCHORS_KEY, trB)
            updated["hits_b"] = JsonArray(nextHits.map(::JsonPrimitive))
            if (nextAnchors.isNotEmpty()) {
                updated[HITS_B_ANCHORS_KEY] = JsonArray(nextAnchors.map(::JsonPrimitive))
            } else {
                updated.remove(HITS_B_ANCHORS_KEY)
            }
        }
        return JsonObject(updated)
    }

    private fun resampleSurfaceSliceEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        val meshId = entry["mesh_id"]?.jsonPrimitive?.contentOrNull ?: return entry
        val tr = lookupTransition(transitions, meshId) ?: return entry
        if (tr.newCount <= 0) return entry
        val updated = entry.toMutableMap()
        var changed = false
        if ("indices" in entry) {
            val rawIndices = entry["indices"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }?.toIntArray() ?: IntArray(0)
            val storedAnchors = entry[TRIANGLE_ANCHORS_KEY]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()
            val sourceAnchors = when {
                storedAnchors != null && storedAnchors.size >= 6 && storedAnchors.size % 6 == 0 -> storedAnchors
                rawIndices.isNotEmpty() && rawIndices.size % 3 == 0 && rawIndices.all { it in 0 until tr.oldCount } ->
                    captureSliceTriangleAnchors(rawIndices, tr.oldCanvasPositions)
                else -> FloatArray(0)
            }
            if (sourceAnchors.isNotEmpty()) {
                val resampledIndices = resampleSliceTriangles(sourceAnchors, tr.newCanvasPositions, tr.newIndices)
                val refreshedAnchors = captureSliceTriangleAnchors(resampledIndices, tr.newCanvasPositions)
                updated["indices"] = JsonArray(resampledIndices.map(::JsonPrimitive))
                updated[TRIANGLE_ANCHORS_KEY] = JsonArray(refreshedAnchors.map(::JsonPrimitive))
                changed = true
            }
        }
        if ("uvs" in entry) {
            val rawUvs = entry["uvs"]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()
            if (rawUvs != null && rawUvs.isNotEmpty()) {
                val srcNorm = entry[REST_POSITIONS_KEY]?.jsonArray?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()
                    ?.takeIf { it.size == rawUvs.size }
                val resampledUvs = resampleVec2WithTransition(rawUvs, srcNorm, tr)
                updated["uvs"] = JsonArray(resampledUvs.map(::JsonPrimitive))
                updated[REST_POSITIONS_KEY] = JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) })
                changed = true
            }
        }
        return if (changed) JsonObject(updated) else entry
    }

    private fun resampleCanvasGeometryEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        if (entry["mesh_baseline"] != null) return entry
        val kind = entry["kind"]?.jsonPrimitive?.contentOrNull
        if (kind in setOf("warp", "rotation")) return entry
        val id = entry["id"]?.jsonPrimitive?.contentOrNull ?: return entry
        val tr = lookupTransition(transitions, id) ?: return entry
        if (tr.newCount <= 0) return entry
        val restJson = entry[REST_POSITIONS_KEY]?.jsonArray
        val storedNorm = restJson?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()

        if (CanvasGeometryJournal.isEncoded(entry)) {
            val n = entry["n"]?.jsonPrimitive?.intOrNull ?: return entry
            val q = entry["q"]?.jsonPrimitive?.intOrNull ?: return entry
            val step = Math.scalb(1f, q)
            val dArr = entry["d"]?.jsonArray?.map { it.jsonPrimitive.long } ?: return entry
            val iArr = entry["i"]?.jsonArray?.map { it.jsonPrimitive.int }
            val newDeltas: FloatArray = when {
                iArr == null && dArr.size == n -> {
                    val oldDeltas = FloatArray(n) { dArr[it] * step }
                    if (n == tr.oldCount * 2) resampleVec2WithTransition(oldDeltas, null, tr)
                    else if (storedNorm != null && storedNorm.size == n) resampleVec2Field(oldDeltas, storedNorm, tr.newNorm)
                    else return entry
                }
                iArr != null && dArr.size == iArr.size * 2 -> {
                    if (n == tr.oldCount * 2) {
                        val oldDeltas = FloatArray(n)
                        for ((k, v) in iArr.withIndex()) {
                            if (v in 0 until tr.oldCount) {
                                oldDeltas[v * 2] = dArr[k * 2] * step
                                oldDeltas[v * 2 + 1] = dArr[k * 2 + 1] * step
                            }
                        }
                        resampleVec2WithTransition(oldDeltas, null, tr)
                    } else if (storedNorm != null && storedNorm.size == n) {
                        val oldDeltas = FloatArray(n)
                        for ((k, v) in iArr.withIndex()) {
                            if (v in 0 until n / 2) {
                                oldDeltas[v * 2] = dArr[k * 2] * step
                                oldDeltas[v * 2 + 1] = dArr[k * 2 + 1] * step
                            }
                        }
                        resampleVec2Field(oldDeltas, storedNorm, tr.newNorm)
                    } else if (storedNorm != null && storedNorm.size == iArr.size * 2) {
                        val movedDeltas = FloatArray(dArr.size) { dArr[it] * step }
                        applySparseAnchoredDeltas(movedDeltas, storedNorm, tr.newNorm)
                    } else return entry
                }
                else -> return entry
            }
            var magnitude = 0f
            for (v in newDeltas) magnitude = max(magnitude, abs(v))
            val nextExp = Math.getExponent(max(magnitude, 1e-30f)) - CANVAS_GEOMETRY_RELATIVE_BITS
            val nextStep = Math.scalb(1.0, nextExp)
            val quantized = LongArray(newDeltas.size) { (newDeltas[it].toDouble() / nextStep).roundToLong() }
            val moved = (0 until tr.newCount).filter { quantized[it * 2] != 0L || quantized[it * 2 + 1] != 0L }
            val sparse = moved.size * 3 < quantized.size
            val updated = entry.toMutableMap()
            updated.remove("i")
            updated["v"] = JsonPrimitive(CanvasGeometryJournal.VERSION)
            updated["n"] = JsonPrimitive(quantized.size)
            updated["q"] = JsonPrimitive(nextExp)
            if (sparse) {
                updated["i"] = JsonArray(moved.map(::JsonPrimitive))
                updated["d"] = JsonArray(moved.flatMap { listOf(JsonPrimitive(quantized[it * 2]), JsonPrimitive(quantized[it * 2 + 1])) })
            } else {
                updated["d"] = JsonArray(quantized.map(::JsonPrimitive))
            }
            updated[REST_POSITIONS_KEY] = JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) })
            return JsonObject(updated)
        } else {
            val rawPoints = entry["points"]?.jsonArray?.map { it.jsonPrimitive.float }?.toFloatArray() ?: return entry
            val nextPoints = when {
                rawPoints.size == tr.oldCount * 2 -> resampleVec2WithTransition(rawPoints, null, tr)
                storedNorm != null && storedNorm.size == rawPoints.size -> {
                    val oldDeltas = FloatArray(rawPoints.size)
                    for (v in 0 until rawPoints.size / 2) {
                        val (rx, ry) = denormalizePoint(storedNorm[v * 2], storedNorm[v * 2 + 1], tr.newCanvasPositions)
                        oldDeltas[v * 2] = rawPoints[v * 2] - rx
                        oldDeltas[v * 2 + 1] = rawPoints[v * 2 + 1] - ry
                    }
                    val newDeltas = resampleVec2Field(oldDeltas, storedNorm, tr.newNorm)
                    FloatArray(tr.newCount * 2) { tr.newCanvasPositions[it] + newDeltas[it] }
                }
                else -> return entry
            }
            return JsonObject(
                entry +
                    ("points" to JsonArray(nextPoints.map(::JsonPrimitive))) +
                    (REST_POSITIONS_KEY to JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) })),
            )
        }
    }

    private fun resampleSetEntry(entry: JsonObject, transitions: Map<String, MeshTransition>): JsonObject {
        val target = entry["target"]?.jsonPrimitive?.contentOrNull ?: return entry
        val kind = target.substringBefore(':', "")
        if (runCatching { RigTargetKind.fromString(kind) }.getOrNull() != RigTargetKind.ART_MESH) return entry
        val meshId = target.substringAfter(':', "")
        val tr = lookupTransition(transitions, meshId) ?: return entry
        val geometry = entry["geometry"] as? JsonObject ?: return entry
        val deltasArr = geometry["positionDeltas"] as? JsonArray ?: return entry
        if (deltasArr.isEmpty() || deltasArr.size % 2 != 0) return entry
        val oldDeltas = FloatArray(deltasArr.size) { deltasArr[it].jsonPrimitive.float }
        val srcNorm = (entry[REST_POSITIONS_KEY] ?: geometry[REST_POSITIONS_KEY])?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.floatOrNull }?.toFloatArray()
            ?.takeIf { it.size == oldDeltas.size }
        if (oldDeltas.size != tr.oldCount * 2 && srcNorm == null) return entry
        val resampled = resampleVec2WithTransition(oldDeltas, srcNorm, tr)
        val nextGeo = JsonObject(geometry + ("positionDeltas" to JsonArray(resampled.map(::JsonPrimitive))))
        return JsonObject(
            entry +
                ("geometry" to nextGeo) +
                (REST_POSITIONS_KEY to JsonArray(tr.newNorm.map { JsonPrimitive(round4(it)) })),
        )
    }

    fun round4(value: Float): Float {
        if (abs(value) < 5e-5f) return 0f
        return (value * 10000f).roundToInt() / 10000f
    }
}
