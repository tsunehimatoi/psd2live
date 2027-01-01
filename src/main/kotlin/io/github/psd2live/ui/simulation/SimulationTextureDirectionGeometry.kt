/**
 * Pure geometry and JSON patch encoding helpers for per-triangle cloth texture directions.
 */
package io.github.psd2live.ui.simulation

import androidx.compose.ui.geometry.Offset
import io.github.psd2live.document.CanvasViewport
import io.github.psd2live.core.sim.SimMeshTextureDirections
import io.github.psd2live.core.sim.SimTextureDirections
import io.github.psd2live.core.sim.SimTriangleDirection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import io.github.psd2live.rig.model.DrawableMesh
import io.github.psd2live.rig.model.RigIrMapper
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Pure geometry and encoding helpers for painted cloth texture directions ([SimTextureDirections]).
 *
 * All triangle basis calculations use evaluated Y-up world coordinates (`DeformedGeometry.worldPositions`)
 * so brush displacements and vertices share the exact same coordinate frame, as specified in
 * `docs/zh/spec/SIM_TEXTURE_DIRECTIONS.md`.
 */
internal object SimulationTextureDirectionGeometry {
	const val DEFAULT_BRUSH_RADIUS = 36f
	const val MIN_BRUSH_RADIUS = 6f
	const val MAX_BRUSH_RADIUS = 200f
	const val MIN_STROKE_WORLD = 2f

	/**
	 * Expresses world displacement `(dx, dy)` in triangle `(a, b, c)`'s local edge basis:
	 * `u * (B - A) + v * (C - A) = (dx, dy)`, canonicalized as an unoriented axis.
	 * Returns null for degenerate triangles or near-zero displacements.
	 */
	fun solveTriangleDirection(
		positions: FloatArray,
		triangleIndex: Int,
		a: Int,
		b: Int,
		c: Int,
		dx: Float,
		dy: Float,
	): SimTriangleDirection? {
		if (hypot(dx, dy) < 1e-4f) return null
		if (maxOf(a, b, c) * 2 + 1 >= positions.size) return null
		val ax = positions[a * 2].toDouble(); val ay = positions[a * 2 + 1].toDouble()
		val e1x = positions[b * 2].toDouble() - ax; val e1y = positions[b * 2 + 1].toDouble() - ay
		val e2x = positions[c * 2].toDouble() - ax; val e2y = positions[c * 2 + 1].toDouble() - ay
		val det = e1x * e2y - e1y * e2x
		if (abs(det) < 1e-8) return null
		val u = (dx.toDouble() * e2y - dy.toDouble() * e2x) / det
		val v = (e1x * dy.toDouble() - e1y * dx.toDouble()) / det
		val scale = maxOf(abs(u), abs(v))
		if (!scale.isFinite() || scale <= 1e-9) return null
		val nu = (u / scale).toFloat()
		val nv = (v / scale).toFloat()
		val sign = if (nu < 0f || (nu == 0f && nv < 0f)) -1f else 1f
		val cu = if (nu == 0f) 0f else sign * nu
		val cv = if (nv == 0f) 0f else sign * nv
		if (!cu.isFinite() || !cv.isFinite() || (cu == 0f && cv == 0f)) return null
		return SimTriangleDirection(triangleIndex, cu, cv)
	}

	/** Reconstructs the unit world-space grain axis `(gx, gy)` for [direction] on triangle `(a, b, c)`. */
	fun worldAxis(positions: FloatArray, a: Int, b: Int, c: Int, direction: SimTriangleDirection): Offset? {
		if (maxOf(a, b, c) * 2 + 1 >= positions.size) return null
		val ax = positions[a * 2].toDouble(); val ay = positions[a * 2 + 1].toDouble()
		val e1x = positions[b * 2].toDouble() - ax; val e1y = positions[b * 2 + 1].toDouble() - ay
		val e2x = positions[c * 2].toDouble() - ax; val e2y = positions[c * 2 + 1].toDouble() - ay
		val wx = direction.u * e1x + direction.v * e2x
		val wy = direction.u * e1y + direction.v * e2y
		val len = hypot(wx, wy)
		if (!len.isFinite() || len <= 1e-8) return null
		return Offset((wx / len).toFloat(), (wy / len).toFloat())
	}

	fun triangleCentroid(positions: FloatArray, a: Int, b: Int, c: Int): Offset = Offset(
		(positions[a * 2] + positions[b * 2] + positions[c * 2]) / 3f,
		(positions[a * 2 + 1] + positions[b * 2 + 1] + positions[c * 2 + 1]) / 3f,
	)

	/** Half-length (in world px) for a rendered grain tick inside triangle `(a, b, c)`. */
	fun triangleTickHalfLength(positions: FloatArray, a: Int, b: Int, c: Int): Float {
		val ax = positions[a * 2]; val ay = positions[a * 2 + 1]
		val bx = positions[b * 2]; val by = positions[b * 2 + 1]
		val cx = positions[c * 2]; val cy = positions[c * 2 + 1]
		val area = abs((bx - ax) * (cy - ay) - (cx - ax) * (by - ay)) * 0.5f
		return (sqrt(area) * 0.42f).coerceIn(3f, 24f)
	}

	/** Distance from point `(px, py)` to line segment `(sx, sy)-(ex, ey)`. */
	fun distanceToSegment(px: Float, py: Float, sx: Float, sy: Float, ex: Float, ey: Float): Float {
		val vx = ex - sx; val vy = ey - sy
		val len2 = vx * vx + vy * vy
		val t = if (len2 > 1e-10f) (((px - sx) * vx + (py - sy) * vy) / len2).coerceIn(0f, 1f) else 0f
		val qx = sx + vx * t; val qy = sy + vy * t
		return hypot(px - qx, py - qy)
	}

	/**
	 * Indices of triangles touched by a circular brush of [radiusWorld] swept from [startWorld] to [endWorld].
	 * Includes triangles whose centroid lies within the capsule swept by the brush, or that directly contain [endWorld].
	 */
	fun touchedTriangles(
		positions: FloatArray,
		indices: IntArray,
		startWorld: Offset,
		endWorld: Offset,
		radiusWorld: Float,
	): List<Int> {
		val triCount = indices.size / 3
		if (triCount <= 0) return emptyList()
		val hit = ArrayList<Int>()
		for (t in 0 until triCount) {
			val a = indices[t * 3]; val b = indices[t * 3 + 1]; val c = indices[t * 3 + 2]
			if (maxOf(a, b, c) * 2 + 1 >= positions.size) continue
			val centroid = triangleCentroid(positions, a, b, c)
			val d = distanceToSegment(centroid.x, centroid.y, startWorld.x, startWorld.y, endWorld.x, endWorld.y)
			if (d <= radiusWorld || pointInTriangle(positions, a, b, c, endWorld.x, endWorld.y)) {
				hit += t
			}
		}
		return hit
	}

	private fun pointInTriangle(positions: FloatArray, a: Int, b: Int, c: Int, px: Float, py: Float): Boolean {
		val ax = positions[a * 2]; val ay = positions[a * 2 + 1]
		val bx = positions[b * 2]; val by = positions[b * 2 + 1]
		val cx = positions[c * 2]; val cy = positions[c * 2 + 1]
		val v0x = cx - ax; val v0y = cy - ay
		val v1x = bx - ax; val v1y = by - ay
		val v2x = px - ax; val v2y = py - ay
		val dot00 = v0x * v0x + v0y * v0y
		val dot01 = v0x * v1x + v0y * v1y
		val dot02 = v0x * v2x + v0y * v2y
		val dot11 = v1x * v1x + v1y * v1y
		val dot12 = v1x * v2x + v1y * v2y
		val denom = dot00 * dot11 - dot01 * dot01
		if (abs(denom) <= 1e-8f) return false
		val inv = 1f / denom
		val u = (dot11 * dot02 - dot01 * dot12) * inv
		val v = (dot00 * dot12 - dot01 * dot02) * inv
		return u >= -1e-4f && v >= -1e-4f && u + v <= 1.0001f
	}

	/** Fills every valid triangle with a uniform world-space axis, or returns null if the paint limit is exceeded. */
	fun fillUniform(mesh: DrawableMesh, positions: FloatArray, dx: Float, dy: Float): Map<Int, SimTriangleDirection>? {
		val out = LinkedHashMap<Int, SimTriangleDirection>()
		val triCount = mesh.indices.size / 3
		for (t in 0 until triCount) {
			val a = mesh.indices[t * 3]; val b = mesh.indices[t * 3 + 1]; val c = mesh.indices[t * 3 + 2]
			val direction = solveTriangleDirection(positions, t, a, b, c, dx, dy) ?: continue
			if (out.size == SimTextureDirections.MAX_TRIANGLES) return null
			out[t] = direction
		}
		return out
	}

	fun patchFits(saved: List<SimMeshTextureDirections>, replacementCounts: Map<String, Int>): Boolean {
		if (replacementCounts.size > SimTextureDirections.MAX_MESHES) return false
		val counts = (saved.associate { it.mesh to it.triangles.size } + replacementCounts).values
		return counts.count { it > 0 } <= SimTextureDirections.MAX_MESHES &&
			counts.sumOf { it.toLong() } <= SimTextureDirections.MAX_TRIANGLES
	}

	fun topologyMatches(field: SimMeshTextureDirections, mesh: DrawableMesh): Boolean =
		field.topology == SimTextureDirections.topology(RigIrMapper.drawableMeshToIr(mesh)) &&
			field.triangles.all { it.triangle < mesh.indices.size / 3 }

	/** Encodes per-mesh texture direction patches for `simulation_put`'s `texture_directions` field. */
	fun encodePatch(entries: List<SimMeshTextureDirections>): JsonArray = buildJsonArray {
		entries.sortedBy { it.mesh }.forEach { entry ->
			addJsonObject {
				put("mesh", entry.mesh)
				put("topology", entry.topology)
				putJsonArray("triangles") {
					entry.triangles.sortedBy { it.triangle }.forEach { sample ->
						addJsonObject {
							put("triangle", sample.triangle)
							put("u", sample.u)
							put("v", sample.v)
						}
					}
				}
			}
		}
	}

	/** Screen-space start/end of the rendered grain line for one painted triangle. */
	fun screenGrainSegment(
		positions: FloatArray,
		a: Int,
		b: Int,
		c: Int,
		direction: SimTriangleDirection,
		viewport: CanvasViewport,
	): Pair<Offset, Offset>? {
		val axis = worldAxis(positions, a, b, c, direction) ?: return null
		val center = triangleCentroid(positions, a, b, c)
		val half = triangleTickHalfLength(positions, a, b, c)
		val p0 = SimulationObstacleGeometry.worldToScreen(center.x - axis.x * half, center.y - axis.y * half, viewport)
		val p1 = SimulationObstacleGeometry.worldToScreen(center.x + axis.x * half, center.y + axis.y * half, viewport)
		return p0 to p1
	}
}
