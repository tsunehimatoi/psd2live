/** Inserts vertices sequentially onto mesh edges or triangles while composing original-vertex weights. */
package io.github.psd2live.core

import io.github.psd2live.rig.edit.MeshTopologyEdit
import io.github.psd2live.rig.edit.VertexSource
import io.github.psd2live.rig.model.DrawableMesh
import kotlin.math.abs

/** Sequential joint-band cuts. Original-vertex coefficients are composed only for the new point. */
class SkeletonPointInsertion(mesh: DrawableMesh, private val rest: FloatArray, capacity: Int) {
    private val positions = mesh.positions.copyOf(rest.size + 2 * capacity)
    private val uvs = mesh.uvs.copyOf(positions.size)
    private val frame = rest.copyOf(positions.size)
    private var indices = mesh.indices
    private val sources = ArrayList<VertexSource>(mesh.vertexCount + capacity).apply {
        repeat(mesh.vertexCount) { add(VertexSource.FromOld(it)) }
    }

    // Points are never extended beyond the silhouette. Its initial bounds give the snap tolerance.
    private val tolerance = maxOf(.5f, (0..1).maxOf { axis ->
        val vertices = rest.indices.step(2)
        (vertices.maxOf { rest[it + axis] } - vertices.minOf { rest[it + axis] }) * 1e-6f
    })

    private fun append(corners: IntArray, weights: FloatArray, edge: Boolean): Int {
        val id = sources.size
        val terms = sortedMapOf<Int, Float>()
        for ((i, corner) in corners.withIndex()) {
            val source = sources[corner]
            if (source is VertexSource.FromOld) terms[corner] = (terms[corner] ?: 0f) + weights[i]
            else {
                source as VertexSource.WeightedOf
                for ((j, root) in source.indices.withIndex())
                    terms[root] = (terms[root] ?: 0f) + weights[i] * source.weights[j]
            }
        }
        sources.add(VertexSource.WeightedOf(terms.keys.toIntArray(), terms.values.toFloatArray()))
        for (axis in 0..1) {
            fun mix(values: FloatArray): Float {
                val a = values[corners[0] * 2 + axis]
                val b = values[corners[1] * 2 + axis]
                return if (edge) a + (b - a) * weights[1]
                    else a * weights[0] + b * weights[1] + values[corners[2] * 2 + axis] * weights[2]
            }
            positions[2 * id + axis] = mix(positions)
            uvs[2 * id + axis] = mix(uvs)
            var value = 0f
            for ((root, weight) in terms) value += rest[root * 2 + axis] * weight
            frame[2 * id + axis] = value
        }
        return id
    }

    fun insert(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        var lo = -1
        var hi = -1
        var best = Float.MAX_VALUE
        var t = 0f
        var face = -1
        var weights = FloatArray(0)
        for (i in indices.indices step 3) {
            val a = indices[i]
            val b = indices[i + 1]
            val c = indices[i + 2]
            for (j in 0..2) {
                val u = indices[i + j]
                val v = indices[i + (j + 1) % 3]
                val l = minOf(u, v)
                val h = maxOf(u, v)
                val ax = frame[l * 2]
                val ay = frame[l * 2 + 1]
                val dx = frame[h * 2] - ax
                val dy = frame[h * 2 + 1] - ay
                val length = dx * dx + dy * dy
                if (length < 1e-12f) continue
                val fraction = (((x - ax) * dx + (y - ay) * dy) / length).coerceIn(0f, 1f)
                val ex = x - (ax + dx * fraction)
                val ey = y - (ay + dy * fraction)
                val distance = ex * ex + ey * ey
                if (distance < best) {
                    best = distance
                    lo = l
                    hi = h
                    t = fraction
                }
            }
            if (face >= 0) continue
            val ax = frame[2 * a]
            val ay = frame[2 * a + 1]
            val bx = frame[2 * b]
            val by = frame[2 * b + 1]
            val cx = frame[2 * c]
            val cy = frame[2 * c + 1]
            val det = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
            if (abs(det) < 1e-12f) continue
            val wa = ((by - cy) * (x - cx) + (cx - bx) * (y - cy)) / det
            val wb = ((cy - ay) * (x - cx) + (ax - cx) * (y - cy)) / det
            val wc = 1f - wa - wb
            if (minOf(wa, wb, wc) >= -1e-4f) {
                face = i
                weights = floatArrayOf(wa, wb, wc)
            }
        }
        if (best <= tolerance * tolerance) {
            t = t.coerceIn(1e-4f, 1f - 1e-4f)
            val id = append(intArrayOf(lo, hi), floatArrayOf(1f - t, t), true)
            // More than two owners are possible on imported, non-manifold meshes.
            val out = IntArray(indices.size * 2)
            var pos = 0
            for (i in indices.indices step 3) {
                val slot = (0..2).firstOrNull { j ->
                    val a = indices[i + j]
                    val b = indices[i+(j + 1) % 3]
                    (a == lo && b == hi) || (a == hi && b == lo)
                }
                if (slot == null) {
                    indices.copyInto(out, pos, i, i + 3)
                    pos += 3
                } else {
                    val other = indices[i + (slot + 2) % 3]
                    out[pos++] = indices[i + slot]
                    out[pos++] = id
                    out[pos++] = other
                    out[pos++] = id
                    out[pos++] = indices[i + (slot + 1) % 3]
                    out[pos++] = other
                }
            }
            indices = out.copyOf(pos)
        } else if (face >= 0) {
            val corners = indices.copyOfRange(face, face + 3)
            val id = append(corners, weights, false)
            val out = IntArray(indices.size + 6)
            indices.copyInto(out, 0, 0, face)
            for (j in 0..2) {
                out[face + 3 * j] = corners[j]
                out[face + 3 * j + 1] = corners[(j + 1) % 3]
                out[face + 3 * j + 2] = id
            }
            indices.copyInto(out, face + 9, face + 3)
            indices = out
        }
    }

    fun result(): Pair<MeshTopologyEdit, FloatArray>? {
        val length = sources.size * 2
        if (length == rest.size) return null
        return MeshTopologyEdit(DrawableMesh(positions.copyOf(length), uvs.copyOf(length), indices), sources) to frame.copyOf(length)
    }
}
