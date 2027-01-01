/** Data model, JSON codec, and artist presets for per-vertex painted simulation collision maps. */
package io.github.psd2live.core.sim

import io.github.psd2live.format.model.MeshGeometry
import kotlinx.serialization.json.*
import kotlin.math.hypot

/**
 * Per-vertex painted collision behavior on a simulated cloth/hair mesh:
 * - [NONE]: free overlap / opening (particle passes freely over or through colliders).
 * - [SOLID]: isotropic 2D exclusion / containment against active collider walls, scaled by [CollisionVertexPaint.weight].
 * - [DIRECTED]: directional keep-out edge along painted world-frame unit vector `(dirX, dirY)` (e.g. left skirt edge
 *   stays to the left, right skirt edge stays to the right, slit edges part to either side, drape tips stay above).
 */
enum class CollisionVertexKind(val code: Int, val jsonName: String) {
	NONE(0, "none"),
	SOLID(1, "solid"),
	DIRECTED(2, "directed");

	companion object {
		fun fromCode(code: Int): CollisionVertexKind = entries.firstOrNull { it.code == code } ?: NONE
		fun parse(text: String?): CollisionVertexKind = entries.firstOrNull {
			it.jsonName.equals(text, ignoreCase = true) || it.name.equals(text, ignoreCase = true)
		} ?: NONE
	}
}

/** One painted vertex in a simulation target mesh's collision map, with optional normalized [0, 1] rest coordinates. */
data class CollisionVertexPaint(
	val vertex: Int,
	val kind: CollisionVertexKind,
	/** Collision firmness `0..1` (0 = free overlap, 1 = rigid surface, intermediate = soft cushion). */
	val weight: Float = 1f,
	/** World-space (Y-up) unit keep-out direction used when [kind] == [CollisionVertexKind.DIRECTED]. */
	val dirX: Float = 0f,
	val dirY: Float = 0f,
	/** Optional normalized [0, 1] rest bounding-box X/Y anchor for automatic remesh resampling. */
	val rx: Float? = null,
	val ry: Float? = null,
) {
	init {
		require(vertex >= 0) { "Collision paint vertex index must be non-negative" }
		require(weight.isFinite() && weight in 0f..1f) { "Collision paint weight must be in 0..1" }
		require(dirX.isFinite() && dirY.isFinite()) { "Collision paint direction must be finite" }
		require((rx == null) == (ry == null)) { "Collision paint rest coordinates rx and ry must be paired" }
		require(rx == null || (rx.isFinite() && ry!!.isFinite())) { "Collision paint rest coordinates must be finite" }
	}

	fun normalized(): CollisionVertexPaint {
		val nRx = rx?.coerceIn(0f, 1f)
		val nRy = ry?.coerceIn(0f, 1f)
		if (kind == CollisionVertexKind.NONE || weight <= 1e-4f) {
			return CollisionVertexPaint(vertex, CollisionVertexKind.NONE, 0f, 0f, 0f, nRx, nRy)
		}
		if (kind == CollisionVertexKind.SOLID) {
			return CollisionVertexPaint(vertex, CollisionVertexKind.SOLID, weight, 0f, 0f, nRx, nRy)
		}
		val len = hypot(dirX.toDouble(), dirY.toDouble()).toFloat()
		return if (len > 1e-5f) {
			CollisionVertexPaint(vertex, CollisionVertexKind.DIRECTED, weight, dirX / len, dirY / len, nRx, nRy)
		} else {
			CollisionVertexPaint(vertex, CollisionVertexKind.SOLID, weight, 0f, 0f, nRx, nRy)
		}
	}
}

/**
 * Painted collision map for one target mesh of a simulation.
 * Presence of an entry for [mesh] means collision is explicitly authored on that mesh (unlisted vertices are [CollisionVertexKind.NONE],
 * i.e. free overlap/opening). When no [SimMeshCollisionPaint] exists on a simulation, legacy automatic behavior applies.
 */
data class SimMeshCollisionPaint(
	val mesh: String,
	val vertices: List<CollisionVertexPaint> = emptyList(),
) {
	init {
		require(mesh.isNotBlank() && mesh.none(Char::isISOControl)) { "Collision paint requires a mesh ID" }
		require(vertices.map { it.vertex }.distinct().size == vertices.size) { "Collision paint vertices must be distinct" }
	}
}

/**
 * Serialization, patching, and 1-click artist starting presets for painted cloth/hair collision maps.
 * Every preset produces ordinary editable vertex data so the user can immediately inspect and repaint
 * any edge, slit, hem, or opening directly on canvas.
 */
object SimCollisionPaint {
	const val FIELD = "collision_paint"
	const val MAX_MESHES = 64
	const val MAX_VERTICES = 32768

	fun decode(raw: JsonElement): List<SimMeshCollisionPaint> {
		val arr = raw.jsonArray
		require(arr.size <= MAX_MESHES) { "Too many collision paint meshes" }
		return arr.map { el ->
			val obj = el.jsonObject
			val mesh = obj.getValue("mesh").jsonPrimitive.content
			val verts = obj["vertices"]?.jsonArray.orEmpty().map { vEl ->
				val v = vEl.jsonObject
				val rxVal = v["rx"]?.jsonPrimitive?.floatOrNull
				val ryVal = v["ry"]?.jsonPrimitive?.floatOrNull
				CollisionVertexPaint(
					vertex = v.getValue("v").jsonPrimitive.int,
					kind = CollisionVertexKind.parse(v["k"]?.jsonPrimitive?.contentOrNull),
					weight = (v["w"]?.jsonPrimitive?.floatOrNull ?: 1f).coerceIn(0f, 1f),
					dirX = v["dx"]?.jsonPrimitive?.floatOrNull ?: 0f,
					dirY = v["dy"]?.jsonPrimitive?.floatOrNull ?: 0f,
					rx = if (rxVal != null && ryVal != null) rxVal else null,
					ry = if (rxVal != null && ryVal != null) ryVal else null,
				).normalized()
			}.filter { it.kind != CollisionVertexKind.NONE && it.weight > 1e-4f }.sortedBy { it.vertex }
			SimMeshCollisionPaint(mesh, verts)
		}.sortedBy { it.mesh }
	}

	fun encode(entries: List<SimMeshCollisionPaint>): JsonArray = buildJsonArray {
		entries.sortedBy { it.mesh }.forEach { entry ->
			addJsonObject {
				put("mesh", entry.mesh)
				putJsonArray("vertices") {
					entry.vertices
						.map(CollisionVertexPaint::normalized)
						.filter { it.kind != CollisionVertexKind.NONE && it.weight > 1e-4f }
						.sortedBy { it.vertex }
						.forEach { v ->
							addJsonObject {
								put("v", v.vertex)
								put("k", v.kind.jsonName)
								if (v.weight != 1f) put("w", v.weight)
								if (v.kind == CollisionVertexKind.DIRECTED) {
									put("dx", v.dirX)
									put("dy", v.dirY)
								}
								if (v.rx != null && v.ry != null) {
									put("rx", v.rx)
									put("ry", v.ry)
								}
							}
						}
				}
			}
		}
	}

	fun patch(saved: List<SimMeshCollisionPaint>, raw: JsonElement?, targets: List<String>): List<SimMeshCollisionPaint> {
		if (raw == null) return saved.filter { it.mesh in targets }
		if (raw is JsonNull) return emptyList()
		val decoded = decode(raw)
		return decoded.filter { it.mesh in targets }.sortedBy { it.mesh }
	}

	/**
	 * Starting preset "Skirt Sides": paints left topological silhouette edges `(-1, 0)` and right edges `(+1, 0)`
	 * while leaving the front/interior completely unpainted (`NONE` = free overlap over legs).
	 * Vertices are editable immediately afterward (e.g. paint slit edges or hem).
	 */
	fun presetSkirtSides(meshId: String, positions: FloatArray, indices: IntArray, pinWeights: FloatArray? = null): SimMeshCollisionPaint {
		val n = positions.size / 2
		if (n == 0 || indices.size < 3) return SimMeshCollisionPaint(meshId, emptyList())
		val edgeCounts = HashMap<Long, Triple<Int, Int, Int>>(indices.size)
		var area2 = 0.0
		var t = 0
		while (t + 2 < indices.size) {
			val i0 = indices[t]; val i1 = indices[t + 1]; val i2 = indices[t + 2]
			t += 3
			if (maxOf(i0, i1, i2) >= n || minOf(i0, i1, i2) < 0) continue
			val ax = positions[i0 * 2].toDouble(); val ay = positions[i0 * 2 + 1].toDouble()
			val bx = positions[i1 * 2].toDouble(); val by = positions[i1 * 2 + 1].toDouble()
			val cx = positions[i2 * 2].toDouble(); val cy = positions[i2 * 2 + 1].toDouble()
			area2 += (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
			for ((u, v) in arrayOf(i0 to i1, i1 to i2, i2 to i0)) {
				val lo = minOf(u, v); val hi = maxOf(u, v)
				val key = (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
				val cur = edgeCounts[key]
				edgeCounts[key] = if (cur == null) Triple(u, v, 1) else cur.copy(third = cur.third + 1)
			}
		}
		val flip = area2 < 0.0
		val sumNx = DoubleArray(n)
		val sumNy = DoubleArray(n)
		val isBoundary = BooleanArray(n)
		for ((uRaw, vRaw, count) in edgeCounts.values) {
			if (count != 1) continue
			val u = if (flip) vRaw else uRaw
			val v = if (flip) uRaw else vRaw
			val ex = positions[v * 2].toDouble() - positions[u * 2].toDouble()
			val ey = positions[v * 2 + 1].toDouble() - positions[u * 2 + 1].toDouble()
			val len = hypot(ex, ey)
			if (len < 1e-6) continue
			// Outward normal for CCW world-space (Y-up) boundary is (ey, -ex)
			sumNx[u] += ey; sumNy[u] += -ex
			sumNx[v] += ey; sumNy[v] += -ex
			isBoundary[u] = true; isBoundary[v] = true
		}
		val out = ArrayList<CollisionVertexPaint>()
		for (i in 0 until n) {
			if (!isBoundary[i]) continue
			if (pinWeights != null && i < pinWeights.size && pinWeights[i] >= 0.99f) continue
			val len = hypot(sumNx[i], sumNy[i])
			if (len < 1e-5) continue
			val nx = (sumNx[i] / len).toFloat()
			if (nx < -0.35f) {
				out += CollisionVertexPaint(i, CollisionVertexKind.DIRECTED, 1f, -1f, 0f)
			} else if (nx > 0.35f) {
				out += CollisionVertexPaint(i, CollisionVertexKind.DIRECTED, 1f, 1f, 0f)
			}
		}
		return withRestAnchors(SimMeshCollisionPaint(meshId, out), positions)
	}

	/** Attaches normalized [0, 1] bounding-box rest coordinates to every painted vertex in [paint]. */
	fun withRestAnchors(paint: SimMeshCollisionPaint, positions: FloatArray): SimMeshCollisionPaint {
		val count = positions.size / 2
		if (count <= 0 || paint.vertices.isEmpty()) return paint
		val norm = io.github.psd2live.core.modifier.RigSimulationWeights.normalizedRestPositions(positions)
		return paint.copy(vertices = paint.vertices.map { v ->
			if (v.vertex in 0 until count) v.copy(rx = norm[v.vertex * 2], ry = norm[v.vertex * 2 + 1]) else v
		})
	}

	/** Starting preset "All Solid": paints all non-pinned vertices as isotropic 2D solid collision. */
	fun presetAllSolid(meshId: String, vertexCount: Int, pinWeights: FloatArray? = null, weight: Float = 1f): SimMeshCollisionPaint {
		val out = ArrayList<CollisionVertexPaint>(vertexCount)
		for (i in 0 until vertexCount) {
			if (pinWeights != null && i < pinWeights.size && pinWeights[i] >= 0.99f) continue
			out += CollisionVertexPaint(i, CollisionVertexKind.SOLID, weight.coerceIn(0.05f, 1f))
		}
		return SimMeshCollisionPaint(meshId, out)
	}

	/** Starting preset "Top Drape": paints all non-pinned vertices to stay above (`+Y`) supporting surfaces. */
	fun presetTopDrape(meshId: String, vertexCount: Int, pinWeights: FloatArray? = null, weight: Float = 1f): SimMeshCollisionPaint {
		val out = ArrayList<CollisionVertexPaint>(vertexCount)
		for (i in 0 until vertexCount) {
			if (pinWeights != null && i < pinWeights.size && pinWeights[i] >= 0.99f) continue
			out += CollisionVertexPaint(i, CollisionVertexKind.DIRECTED, weight.coerceIn(0.05f, 1f), 0f, 1f)
		}
		return SimMeshCollisionPaint(meshId, out)
	}

	/** Overload taking [MeshGeometry] directly (world positions). */
	fun presetSkirtSides(meshId: String, geom: MeshGeometry, pinWeights: FloatArray? = null): SimMeshCollisionPaint =
		presetSkirtSides(meshId, geom.positions.shared(), geom.indices.shared(), pinWeights)
}
