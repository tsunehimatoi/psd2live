/** Defines cubic Bezier cut curves and geometry queries for ArtMesh splitting. */
package io.github.psd2live.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.hypot
import kotlin.math.max

/** How split pieces generate their resulting ArtMesh topology upon confirmation. */
enum class SplitMeshRebuildMode(val jsonName: String) {
    /** Rebuilds cut seams cleanly while preserving unaffected interior vertices verbatim. */
    LOCAL_REBUILD("local_rebuild"),
    /** Clips existing triangles along the cut/overlap boundary without remeshing. */
    CLIP_ONLY("clip_only"),
    /** Rebuilds each split piece's mesh from scratch using its resulting artwork pixels. */
    FULL_REBUILD("full_rebuild");

    companion object {
        fun fromJson(raw: String?): SplitMeshRebuildMode =
            entries.firstOrNull { it.jsonName == raw } ?: LOCAL_REBUILD
    }
}

/**
 * A Photoshop-style cubic Bezier anchor in canvas coordinates.
 * When [smooth] is true, dragging one handle mirrors the opposite handle; Alt-dragging breaks symmetry.
 */
data class SplitBezierAnchor(
    val x: Float,
    val y: Float,
    val handleInX: Float = x,
    val handleInY: Float = y,
    val handleOutX: Float = x,
    val handleOutY: Float = y,
    val smooth: Boolean = false,
) {
    fun movedBy(dx: Float, dy: Float): SplitBezierAnchor = copy(
        x = x + dx,
        y = y + dy,
        handleInX = handleInX + dx,
        handleInY = handleInY + dy,
        handleOutX = handleOutX + dx,
        handleOutY = handleOutY + dy,
    )

    fun withHandleOut(hx: Float, hy: Float, mirrorIn: Boolean): SplitBezierAnchor = if (mirrorIn) {
        copy(
            handleOutX = hx,
            handleOutY = hy,
            handleInX = 2f * x - hx,
            handleInY = 2f * y - hy,
            smooth = true,
        )
    } else {
        copy(handleOutX = hx, handleOutY = hy, smooth = false)
    }

    fun withHandleIn(hx: Float, hy: Float, mirrorOut: Boolean): SplitBezierAnchor = if (mirrorOut) {
        copy(
            handleInX = hx,
            handleInY = hy,
            handleOutX = 2f * x - hx,
            handleOutY = 2f * y - hy,
            smooth = true,
        )
    } else {
        copy(handleInX = hx, handleInY = hy, smooth = false)
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("x", JsonPrimitive(x)); put("y", JsonPrimitive(y))
        put("in_x", JsonPrimitive(handleInX)); put("in_y", JsonPrimitive(handleInY))
        put("out_x", JsonPrimitive(handleOutX)); put("out_y", JsonPrimitive(handleOutY))
        put("smooth", JsonPrimitive(smooth))
    }

    companion object {
        fun fromJson(obj: JsonObject): SplitBezierAnchor {
            val x = obj.getValue("x").jsonPrimitive.float
            val y = obj.getValue("y").jsonPrimitive.float
            return SplitBezierAnchor(
                x = x,
                y = y,
                handleInX = obj["in_x"]?.jsonPrimitive?.float ?: x,
                handleInY = obj["in_y"]?.jsonPrimitive?.float ?: y,
                handleOutX = obj["out_x"]?.jsonPrimitive?.float ?: x,
                handleOutY = obj["out_y"]?.jsonPrimitive?.float ?: y,
                smooth = obj["smooth"]?.jsonPrimitive?.boolean ?: false,
            )
        }
    }
}

/**
 * One Bezier cut line in an ArtMesh split session, with independent left/right feathering and overlap.
 *
 * Left/Right orientation follows the curve's traversal order (anchor 0 -> anchor N-1):
 * for tangent `(dx, dy)`, left normal is `(-dy, dx)` (screen-left when going downward, or counter-clockwise
 * in standard canvas coordinates where +Y points down: `left = (dy, -dx)`? Wait — in screen coords (+X right, +Y down),
 * walking forward along `(dx, dy)` puts `(dy, -dx)` to your LEFT and `(-dy, dx)` to your RIGHT!).
 */
data class SplitCutCurve(
    val id: String,
    val anchors: List<SplitBezierAnchor>,
    val closed: Boolean = false,
    val leftFeatherPx: Float = 0f,
    val rightFeatherPx: Float = 0f,
    val leftOverlapPx: Float = 0f,
    val rightOverlapPx: Float = 0f,
) {
    val segmentCount: Int get() = if (anchors.size < 2) 0 else if (closed) anchors.size else anchors.size - 1

    fun segmentEndpoints(segmentIndex: Int): Pair<SplitBezierAnchor, SplitBezierAnchor> {
        val a = anchors[segmentIndex]
        val b = anchors[(segmentIndex + 1) % anchors.size]
        return a to b
    }

    /** Reverses curve direction and swaps left/right parameters so visual bands stay consistent or can be flipped. */
    fun reversed(swapParams: Boolean = false): SplitCutCurve {
        val revAnchors = anchors.asReversed().map { a ->
            SplitBezierAnchor(
                x = a.x, y = a.y,
                handleInX = a.handleOutX, handleInY = a.handleOutY,
                handleOutX = a.handleInX, handleOutY = a.handleInY,
                smooth = a.smooth,
            )
        }
        return if (swapParams) {
            copy(
                anchors = revAnchors,
                leftFeatherPx = rightFeatherPx, rightFeatherPx = leftFeatherPx,
                leftOverlapPx = rightOverlapPx, rightOverlapPx = leftOverlapPx,
            )
        } else {
            copy(anchors = revAnchors)
        }
    }

    /** Exact de Casteljau insertion of a new anchor at parameter `t` along [segmentIndex] without changing the curve shape. */
    fun insertAnchorAt(segmentIndex: Int, t: Float): SplitCutCurve {
        if (segmentIndex !in 0 until segmentCount) return this
        val u = t.coerceIn(0.02f, 0.98f)
        val nextIndex = (segmentIndex + 1) % anchors.size
        val a = anchors[segmentIndex]
        val b = anchors[nextIndex]
        val p0x = a.x; val p0y = a.y
        val p1x = a.handleOutX; val p1y = a.handleOutY
        val p2x = b.handleInX; val p2y = b.handleInY
        val p3x = b.x; val p3y = b.y

        fun lerp(v0: Float, v1: Float) = v0 + (v1 - v0) * u
        val q0x = lerp(p0x, p1x); val q0y = lerp(p0y, p1y)
        val q1x = lerp(p1x, p2x); val q1y = lerp(p1y, p2y)
        val q2x = lerp(p2x, p3x); val q2y = lerp(p2y, p3y)
        val r0x = lerp(q0x, q1x); val r0y = lerp(q0y, q1y)
        val r1x = lerp(q1x, q2x); val r1y = lerp(q1y, q2y)
        val sx = lerp(r0x, r1x); val sy = lerp(r0y, r1y)

        val updatedA = a.copy(handleOutX = q0x, handleOutY = q0y)
        val inserted = SplitBezierAnchor(sx, sy, r0x, r0y, r1x, r1y, smooth = true)
        val updatedB = b.copy(handleInX = q2x, handleInY = q2y)

        val out = anchors.toMutableList()
        out[segmentIndex] = updatedA
        out[nextIndex] = updatedB
        if (nextIndex == 0 && closed) {
            out.add(inserted)
        } else {
            out.add(segmentIndex + 1, inserted)
        }
        return copy(anchors = out)
    }

    /** Adaptive flattening of all cubic Bezier segments into a polyline within [tolerancePx]. */
    fun flatten(tolerancePx: Float = 0.5f): List<Pair<Float, Float>> {
        if (anchors.isEmpty()) return emptyList()
        if (anchors.size == 1) return listOf(anchors[0].x to anchors[0].y)
        val out = ArrayList<Pair<Float, Float>>(anchors.size * 8)
        out += anchors[0].x to anchors[0].y
        val tol2 = max(tolerancePx, 0.1f).let { it * it }
        for (seg in 0 until segmentCount) {
            val (a, b) = segmentEndpoints(seg)
            flattenCubic(
                a.x, a.y, a.handleOutX, a.handleOutY, b.handleInX, b.handleInY, b.x, b.y,
                tol2, 0, out,
            )
        }
        return out
    }

    /**
     * Generates an offset polyline on the Left (`side = +1`) or Right (`side = -1`) side of the curve
     * for visualizing overlap or feather bands on the canvas.
     */
    fun offsetRibbon(side: Int, distancePx: Float, tolerancePx: Float = 1.5f): List<Pair<Float, Float>> {
        if (distancePx <= 0.25f) return emptyList()
        val poly = flatten(tolerancePx)
        if (poly.size < 2) return emptyList()
        val sign = if (side >= 0) 1f else -1f
        val out = ArrayList<Pair<Float, Float>>(poly.size)
        for (i in poly.indices) {
            val (nx, ny) = vertexLeftNormal(poly, i, closed)
            out += (poly[i].first + nx * sign * distancePx) to (poly[i].second + ny * sign * distancePx)
        }
        return out
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("anchors", JsonArray(anchors.map { it.toJson() }))
        put("closed", JsonPrimitive(closed))
        put("left_feather_px", JsonPrimitive(leftFeatherPx))
        put("right_feather_px", JsonPrimitive(rightFeatherPx))
        put("left_overlap_px", JsonPrimitive(leftOverlapPx))
        put("right_overlap_px", JsonPrimitive(rightOverlapPx))
    }

    companion object {
        fun fromJson(obj: JsonObject): SplitCutCurve = SplitCutCurve(
            id = obj["id"]?.jsonPrimitive?.content ?: "cut",
            anchors = obj.getValue("anchors").jsonArray.map { SplitBezierAnchor.fromJson(it.jsonObject) },
            closed = obj["closed"]?.jsonPrimitive?.boolean ?: false,
            leftFeatherPx = (obj["left_feather_px"]?.jsonPrimitive?.float ?: 0f).coerceAtLeast(0f),
            rightFeatherPx = (obj["right_feather_px"]?.jsonPrimitive?.float ?: 0f).coerceAtLeast(0f),
            leftOverlapPx = (obj["left_overlap_px"]?.jsonPrimitive?.float ?: 0f).coerceAtLeast(0f),
            rightOverlapPx = (obj["right_overlap_px"]?.jsonPrimitive?.float ?: 0f).coerceAtLeast(0f),
        )

        /**
         * In canvas/screen coordinates (+X right, +Y down), walking along `(dx, dy)` has its
         * visual LEFT normal at `(dy, -dx)` normalized.
         */
        fun leftNormal(dx: Float, dy: Float): Pair<Float, Float> {
            val len = hypot(dx, dy)
            return if (len < 1e-6f) 0f to -1f else (dy / len) to (-dx / len)
        }

        fun vertexLeftNormal(poly: List<Pair<Float, Float>>, index: Int, closed: Boolean): Pair<Float, Float> {
            val n = poly.size
            val prev = when {
                index > 0 -> poly[index - 1]
                closed && n > 2 -> poly[n - 2]
                else -> null
            }
            val next = when {
                index + 1 < n -> poly[index + 1]
                closed && n > 2 -> poly[1]
                else -> null
            }
            val cur = poly[index]
            var nx = 0f
            var ny = 0f
            if (prev != null) {
                val (lx, ly) = leftNormal(cur.first - prev.first, cur.second - prev.second)
                nx += lx; ny += ly
            }
            if (next != null) {
                val (lx, ly) = leftNormal(next.first - cur.first, next.second - cur.second)
                nx += lx; ny += ly
            }
            val len = hypot(nx, ny)
            return if (len < 1e-5f) {
                if (next != null) leftNormal(next.first - cur.first, next.second - cur.second)
                else if (prev != null) leftNormal(cur.first - prev.first, cur.second - prev.second)
                else 0f to -1f
            } else {
                (nx / len) to (ny / len)
            }
        }

        /**
         * Signed distance from `(px, py)` to [polyline]: positive on the visual LEFT of traversal,
         * negative on the visual RIGHT.
         */
        fun signedDistanceToPolyline(px: Float, py: Float, polyline: List<Pair<Float, Float>>, closed: Boolean): Float {
            if (polyline.size < 2) return Float.POSITIVE_INFINITY
            var bestDist2 = Float.POSITIVE_INFINITY
            var bestSign = 1f
            for (i in 0 until polyline.lastIndex) {
                val ax = polyline[i].first; val ay = polyline[i].second
                val bx = polyline[i + 1].first; val by = polyline[i + 1].second
                val dx = bx - ax; val dy = by - ay
                val len2 = dx * dx + dy * dy
                if (len2 < 1e-10f) continue
                val t = (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
                val cx = ax + dx * t; val cy = ay + dy * t
                val vx = px - cx; val vy = py - cy
                val d2 = vx * vx + vy * vy
                if (d2 < bestDist2) {
                    bestDist2 = d2
                    // Dot with left normal (dy, -dx): positive => Left, negative => Right.
                    val dotLeft = if (t <= 1e-4f && i > 0) {
                        val (nx, ny) = vertexLeftNormal(polyline, i, closed)
                        vx * nx + vy * ny
                    } else if (t >= 1f - 1e-4f && i + 1 < polyline.lastIndex) {
                        val (nx, ny) = vertexLeftNormal(polyline, i + 1, closed)
                        vx * nx + vy * ny
                    } else {
                        vx * dy - vy * dx
                    }
                    bestSign = if (dotLeft >= 0f) 1f else -1f
                }
            }
            return bestSign * kotlin.math.sqrt(bestDist2)
        }

        /** Closest point on any cubic Bezier segment of [curve] to `(px, py)`: returns `(segmentIndex, t, distance)`. */
        fun nearestOnCurve(curve: SplitCutCurve, px: Float, py: Float, stepsPerSegment: Int = 24): Triple<Int, Float, Float>? {
            if (curve.segmentCount == 0) return null
            var bestSeg = -1
            var bestT = 0f
            var bestDist2 = Float.POSITIVE_INFINITY
            for (seg in 0 until curve.segmentCount) {
                val (a, b) = curve.segmentEndpoints(seg)
                var prevX = a.x; var prevY = a.y
                for (step in 1..stepsPerSegment) {
                    val t1 = step.toFloat() / stepsPerSegment
                    val (curX, curY) = evalCubic(a, b, t1)
                    val dx = curX - prevX; val dy = curY - prevY
                    val len2 = dx * dx + dy * dy
                    val frac = if (len2 < 1e-8f) 0f else (((px - prevX) * dx + (py - prevY) * dy) / len2).coerceIn(0f, 1f)
                    val cx = prevX + dx * frac; val cy = prevY + dy * frac
                    val d2 = (px - cx) * (px - cx) + (py - cy) * (py - cy)
                    if (d2 < bestDist2) {
                        bestDist2 = d2
                        bestSeg = seg
                        val t0 = (step - 1).toFloat() / stepsPerSegment
                        bestT = t0 + (t1 - t0) * frac
                    }
                    prevX = curX; prevY = curY
                }
            }
            return if (bestSeg >= 0) Triple(bestSeg, bestT, kotlin.math.sqrt(bestDist2)) else null
        }

        fun evalCubic(a: SplitBezierAnchor, b: SplitBezierAnchor, t: Float): Pair<Float, Float> {
            val u = 1f - t
            val u2 = u * u; val t2 = t * t
            val x = u2 * u * a.x + 3f * u2 * t * a.handleOutX + 3f * u * t2 * b.handleInX + t2 * t * b.x
            val y = u2 * u * a.y + 3f * u2 * t * a.handleOutY + 3f * u * t2 * b.handleInY + t2 * t * b.y
            return x to y
        }

        private fun flattenCubic(
            x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float,
            tol2: Float, depth: Int, out: MutableList<Pair<Float, Float>>,
        ) {
            if (depth >= 10) {
                out += x3 to y3
                return
            }
            val dx = x3 - x0; val dy = y3 - y0
            val len2 = dx * dx + dy * dy
            val flat = if (len2 < 1e-8f) {
                val d1 = (x1 - x0) * (x1 - x0) + (y1 - y0) * (y1 - y0)
                val d2 = (x2 - x0) * (x2 - x0) + (y2 - y0) * (y2 - y0)
                max(d1, d2) <= tol2
            } else {
                val c1 = (x1 - x0) * dy - (y1 - y0) * dx
                val c2 = (x2 - x0) * dy - (y2 - y0) * dx
                max(c1 * c1, c2 * c2) <= tol2 * len2
            }
            if (flat) {
                out += x3 to y3
                return
            }
            val x01 = (x0 + x1) * 0.5f; val y01 = (y0 + y1) * 0.5f
            val x12 = (x1 + x2) * 0.5f; val y12 = (y1 + y2) * 0.5f
            val x23 = (x2 + x3) * 0.5f; val y23 = (y2 + y3) * 0.5f
            val x012 = (x01 + x12) * 0.5f; val y012 = (y01 + y12) * 0.5f
            val x123 = (x12 + x23) * 0.5f; val y123 = (y12 + y23) * 0.5f
            val mx = (x012 + x123) * 0.5f; val my = (y012 + y123) * 0.5f
            flattenCubic(x0, y0, x01, y01, x012, y012, mx, my, tol2, depth + 1, out)
            flattenCubic(mx, my, x123, y123, x23, y23, x3, y3, tol2, depth + 1, out)
        }
    }
}
