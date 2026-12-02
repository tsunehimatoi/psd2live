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
internal class SkeletonSurfaceFairing(rest: FloatArray, triangles: IntArray) {
    private val offsets = IntArray(rest.size / 2 + 1)
    private val adjacent: IntArray
    private val weights: DoubleArray

    init {
        val neighbors = Array(rest.size / 2) { mutableListOf<Pair<Int, Double>>() }
        val surface = Array(rest.size / 2) { mutableListOf<Pair<Int, Double>>() }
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
		for ((key, cotangent) in cotangents) {
			val a = (key ushr 32).toInt(); val b = key.toInt(); val weight = cotangent.coerceAtLeast(1e-6)
			surface[a] += b to weight; surface[b] += a to weight
		}
		for ((key, count) in edges) if (count == 1) {
			val a = (key ushr 32).toInt(); val b = key.toInt()
			val length = hypot((rest[a * 2] - rest[b * 2]).toDouble(), (rest[a * 2 + 1] - rest[b * 2 + 1]).toDouble()).coerceAtLeast(1e-6)
			neighbors[a] += b to length; neighbors[b] += a to length
		}
        // Two contour neighbours interpolate by opposite edge length. Leave junctions fixed.
        for (v in surface.indices) {
            val boundary = neighbors[v]
            if (boundary.isNotEmpty()) {
                surface[v].clear()
                if (boundary.size == 2) {
                    surface[v].add(boundary[0].first to boundary[1].second)
                    surface[v].add(boundary[1].first to boundary[0].second)
                }
            }
            offsets[v + 1] = offsets[v] + surface[v].size
        }
        adjacent = IntArray(offsets.last())
        weights = DoubleArray(adjacent.size)
        for (v in surface.indices) {
            val sum = surface[v].sumOf { it.second }
            for ((index, edge) in surface[v].withIndex()) {
                adjacent[offsets[v] + index] = edge.first * 2
                weights[offsets[v] + index] = edge.second / sum
            }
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
