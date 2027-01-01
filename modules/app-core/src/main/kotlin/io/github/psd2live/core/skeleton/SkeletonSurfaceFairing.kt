/**
 * Taubin lambda/mu surface fairing filter for movable joint mesh vertices.
 */
package io.github.psd2live.core

import kotlin.math.hypot
import kotlin.math.abs

/** Taubin's lambda/mu signal filter (SIGGRAPH 1995) on the movable joint surface.
 * https://research.ibm.com/publications/signal-processing-approach-to-fair-surface-design
 * A positive and negative Laplacian pass suppress alternating wrinkles without the systematic
 * shrinkage of repeated positive averaging. Interior cotangent weights smooth the deformation
 * between contour vertices, where the painted silhouette often lies. Boundary arc lengths keep
 * straight contour sections fixed. The pose mask pins rigid handles and closed contact points.
 */
class SkeletonSurfaceFairing(rest: FloatArray, triangles: IntArray) {
    private val offsets = IntArray(rest.size / 2 + 1)
    private val adjacent: IntArray
    private val weights: DoubleArray

    init {
		val edges = HashMap<Long, Int>()
		val cotangents = HashMap<Long, Double>()
		for (i in triangles.indices step 3) for (k in 0..2) {
			val a = triangles[i + k]; val b = triangles[i + (k + 1) % 3]
			val c = triangles[i + (k + 2) % 3]
			val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
			edges[key] = (edges[key] ?: 0) + 1
			val ux = (rest[a * 2] - rest[c * 2]).toDouble(); val uy = (rest[a * 2 + 1] - rest[c * 2 + 1]).toDouble()
			val vx = (rest[b * 2] - rest[c * 2]).toDouble(); val vy = (rest[b * 2 + 1] - rest[c * 2 + 1]).toDouble()
			val area = abs(ux * vy - uy * vx)
			cotangents[key] = (cotangents[key] ?: 0.0) + if (area > 1e-8) (ux * vx + uy * vy) / area else 0.0
		}
        val degree = IntArray(rest.size / 2)
        val boundary = IntArray(degree.size)
        for ((key, count) in edges) {
            val a = (key ushr 32).toInt()
            val b = key.toInt()
            degree[a]++
            degree[b]++
            if (count == 1) {
                boundary[a]++
                boundary[b]++
            }
        }
        for (v in degree.indices) {
            val count = when (boundary[v]) { 0 -> degree[v]; 2 -> 2; else -> 0 }
            offsets[v + 1] = offsets[v] + count
        }
        adjacent = IntArray(offsets.last())
        weights = DoubleArray(adjacent.size)
        val cursor = offsets.copyOf()
        fun append(v: Int, neighbor: Int, weight: Double) {
            val slot = cursor[v]++
            adjacent[slot] = 2 * neighbor
            weights[slot] = weight
        }
        for ((key, cotangent) in cotangents) {
            val a = (key ushr 32).toInt()
            val b = key.toInt()
            val weight = cotangent.coerceAtLeast(1e-6)
            if (boundary[a] == 0) append(a, b, weight)
            if (boundary[b] == 0) append(b, a, weight)
        }
        for ((key, count) in edges) if (count == 1) {
            val a = (key ushr 32).toInt()
            val b = key.toInt()
            val length = hypot((rest[a * 2] - rest[b * 2]).toDouble(),
                (rest[a * 2 + 1] - rest[b * 2 + 1]).toDouble()).coerceAtLeast(1e-6)
            if (boundary[a] == 2) append(a, b, length)
            if (boundary[b] == 2) append(b, a, length)
        }
        for (v in degree.indices) {
            val start = offsets[v]
            if (boundary[v] == 2) {
                // Contour interpolation uses the opposite edge length.
                val first = weights[start]
                weights[start] = weights[start + 1]
                weights[start + 1] = first
            }
            var sum = 0.0
            for (i in start until offsets[v + 1]) sum += weights[i]
            for (i in start until offsets[v + 1]) weights[i] /= sum
        }
    }

    fun apply(points: FloatArray, mask: DoubleArray) {
        val active = IntArray(mask.size)
        var count = 0
        for (v in mask.indices) if (mask[v] > 0.0 && offsets[v] < offsets[v + 1]) active[count++] = v
        if (count == 0) return
        var source = points
        var destination = points.copyOf()
        repeat(8) { pass ->
            val coefficient = if (pass % 2 == 0) .5 else -1.0 / 1.9
            for (index in 0 until count) {
                val v = active[index]
                var x = 0.0
                var y = 0.0
                for (j in offsets[v] until offsets[v + 1]) {
                    x += source[adjacent[j]] * weights[j]
                    y += source[adjacent[j] + 1] * weights[j]
                }
                val gain = coefficient * mask[v]
                destination[2 * v] = (source[2 * v] + gain * (x - source[2 * v])).toFloat()
                destination[2 * v + 1] = (source[2 * v + 1] + gain * (y - source[2 * v + 1])).toFloat()
            }
            val swap = source
            source = destination
            destination = swap
        }
    }
}
