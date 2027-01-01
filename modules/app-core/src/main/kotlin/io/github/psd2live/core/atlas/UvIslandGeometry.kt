/** Coarse triangle-occupancy helpers for UV island overlap clustering and interior hollow cavity detection. */
package io.github.psd2live.core.atlas

import io.github.psd2live.document.scene.ArtMeshNode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Coarse triangle-occupancy helpers for UV island clustering and interior hole detection. */
object UvIslandGeometry {
	/** Clusters meshes on the same AssetId whose coarse triangle occupancy cells actually overlap. */
	fun clusterOverlappingMeshes(meshes: List<ArtMeshNode>, w: Int, h: Int): List<List<ArtMeshNode>> {
		if (meshes.size <= 1) return listOf(meshes)
		val parent = IntArray(meshes.size) { it }
		fun find(x: Int): Int {
			var cur = x
			while (parent[cur] != cur) { parent[cur] = parent[parent[cur]]; cur = parent[cur] }
			return cur
		}
		fun union(a: Int, b: Int) {
			val ra = find(a); val rb = find(b)
			if (ra != rb) parent[rb] = ra
		}
		val cellPx = max(8, max(w, h) / 128)
		val gw = ((w + cellPx - 1) / cellPx).coerceAtLeast(1)
		val gh = ((h + cellPx - 1) / cellPx).coerceAtLeast(1)
		val invCell = 1f / cellPx
		val owner = HashMap<Long, Int>(meshes.size * 16)
		for (i in meshes.indices) {
			val m = meshes[i]; val uvs = m.assetUvs; val idx = m.indices
			if (idx.size < 3) continue
			var t = 0
			while (t + 2 < idx.size) {
				val ia = idx[t] * 2; val ib = idx[t + 1] * 2; val ic = idx[t + 2] * 2; t += 3
				if (ia < 0 || ia + 1 >= uvs.size || ib < 0 || ib + 1 >= uvs.size || ic < 0 || ic + 1 >= uvs.size) continue
				val ax = uvs[ia] * invCell; val ay = uvs[ia + 1] * invCell
				val bx = uvs[ib] * invCell; val by = uvs[ib + 1] * invCell
				val cx = uvs[ic] * invCell; val cy = uvs[ic + 1] * invCell
				val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
				if (abs(denom) < 1e-6f) continue
				val invD = 1f / denom
				val x0 = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, gw - 1)
				val x1 = ceil(max(ax, max(bx, cx))).toInt().coerceIn(0, gw - 1)
				val y0 = floor(min(ay, min(by, cy))).toInt().coerceIn(0, gh - 1)
				val y1 = ceil(max(ay, max(by, cy))).toInt().coerceIn(0, gh - 1)
				for (y in y0..y1) {
					val py = y + 0.5f; val rowKey = y.toLong() shl 32
					for (x in x0..x1) {
						val px = x + 0.5f
						val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) * invD
						val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) * invD
						if (w0 >= -1e-4f && w1 >= -1e-4f && 1f - w0 - w1 >= -1e-4f) {
							val key = rowKey or (x.toLong() and 0xFFFFFFFFL)
							val prev = owner.putIfAbsent(key, i)
							if (prev != null && prev != i) union(prev, i)
						}
					}
				}
			}
		}
		val groups = LinkedHashMap<Int, MutableList<ArtMeshNode>>()
		for (i in meshes.indices) groups.getOrPut(find(i)) { ArrayList() }.add(meshes[i])
		return groups.values.toList()
	}

	/** Quick coarse check whether a triangle mesh contains an interior hollow cavity big enough to host another island. */
	fun detectHollowInTriangles(uvs: FloatArray, indices: IntArray, w: Int, h: Int, cellPx: Int): Boolean {
		val gw = ((w + cellPx - 1) / cellPx).coerceAtLeast(1)
		val gh = ((h + cellPx - 1) / cellPx).coerceAtLeast(1)
		if (gw < 4 || gh < 4 || indices.size < 3) return false
		val uvSize = uvs.size
		val occ = BooleanArray(gw * gh)
		val invCell = 1f / cellPx
		var t = 0
		while (t + 2 < indices.size) {
			val ia = indices[t] * 2; val ib = indices[t + 1] * 2; val ic = indices[t + 2] * 2
			t += 3
			if (ia < 0 || ia + 1 >= uvSize || ib < 0 || ib + 1 >= uvSize || ic < 0 || ic + 1 >= uvSize) continue
			val ax = uvs[ia] * invCell; val ay = uvs[ia + 1] * invCell
			val bx = uvs[ib] * invCell; val by = uvs[ib + 1] * invCell
			val cx = uvs[ic] * invCell; val cy = uvs[ic + 1] * invCell
			val denom = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
			if (abs(denom) < 1e-6f) continue
			val invD = 1f / denom
			val x0 = floor(min(ax, min(bx, cx))).toInt().coerceIn(0, gw - 1)
			val x1 = ceil(max(ax, max(bx, cx))).toInt().coerceIn(0, gw - 1)
			val y0 = floor(min(ay, min(by, cy))).toInt().coerceIn(0, gh - 1)
			val y1 = ceil(max(ay, max(by, cy))).toInt().coerceIn(0, gh - 1)
			for (y in y0..y1) {
				val py = y + 0.5f
				val row = y * gw
				for (x in x0..x1) {
					val px = x + 0.5f
					val w0 = ((by - cy) * (px - cx) + (cx - bx) * (py - cy)) * invD
					val w1 = ((cy - ay) * (px - cx) + (ax - cx) * (py - cy)) * invD
					val w2 = 1f - w0 - w1
					if (w0 >= -1e-4f && w1 >= -1e-4f && w2 >= -1e-4f) occ[row + x] = true
				}
			}
		}
		return countInteriorHoleCells(occ, gw, gh) >= 4
	}

	private fun countInteriorHoleCells(occ: BooleanArray, gw: Int, gh: Int): Int {
		val outside = BooleanArray(gw * gh)
		val queue = IntArray(gw * gh)
		var head = 0; var tail = 0
		fun push(idx: Int) {
			if (!occ[idx] && !outside[idx]) { outside[idx] = true; queue[tail++] = idx }
		}
		for (x in 0 until gw) { push(x); push((gh - 1) * gw + x) }
		for (y in 0 until gh) { push(y * gw); push(y * gw + gw - 1) }
		while (head < tail) {
			val cur = queue[head++]
			val x = cur % gw; val y = cur / gw
			if (x > 0) push(cur - 1)
			if (x + 1 < gw) push(cur + 1)
			if (y > 0) push(cur - gw)
			if (y + 1 < gh) push(cur + gw)
		}
		var holes = 0
		for (i in occ.indices) if (!occ[i] && !outside[i]) holes++
		return holes
	}
}
