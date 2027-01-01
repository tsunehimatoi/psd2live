/** Binary mask island labeling, distance transform, and contour roughness metrics. */
package io.github.psd2live.application

import kotlin.math.*

/** Measurements only. Island labels and boundaries are never used to create or split artwork. */
class HdMask(val w: Int, val h: Int) {
    val size = w * h
    fun edge(mask: BooleanArray) = BooleanArray(size) { i ->
        mask[i] && (i < w || i >= size - w || i % w == 0 || i % w == w - 1 ||
            !mask[i - 1] || !mask[i + 1] || !mask[i - w] || !mask[i + w])
    }

    data class Islands(val labels: IntArray, val areas: IntArray, val starts: IntArray, val touches: BooleanArray) {
        val count get() = areas.size - 1
        val main = (1 until areas.size).maxByOrNull { areas[it] } ?: 0
        val total = areas.sum()
        val share = areas[main].toDouble() / max(1, total)
        val specks = areas.drop(1).count { it <= max(4, min(32, ceil(total * .00002).toInt())) } -
            (if (main != 0 && areas[main] <= max(4, min(32, ceil(total * .00002).toInt()))) 1 else 0)
    }

    fun islands(mask: BooleanArray, diagonal: Boolean = true): Islands {
        val ids = IntArray(size)
        val queue = IntArray(size)
        val areas = mutableListOf(0)
        val starts = mutableListOf(0)
        val touches = mutableListOf(false)
        for (i in mask.indices) {
            if (!mask[i] || ids[i] != 0) continue
            val id = areas.size
            var head = 0
            var end = 1
            queue[0] = i
            ids[i] = id
            var border = false
            while (head < end) {
                val p = queue[head++]
                val x = p % w
                val y = p / w
                if (x == 0 || x == w - 1 || y == 0 || y == h - 1) border = true
                for (dy in - 1..1) for (dx in - 1..1) {
                    if ((!diagonal && dx * dy != 0) || x + dx !in 0 until w || y + dy !in 0 until h) continue
                    val q = p + dx + dy * w
                    if (mask[q] && ids[q] == 0) { queue[end++] = q; ids[q] = id }
                }
            }
            starts += i
            areas += end
            touches += border
        }
        return Islands(ids, areas.toIntArray(), starts.toIntArray(), touches.toBooleanArray())
    }

    /** Exact separable squared Euclidean distance transform with nearest input site. */
    fun nearest(sites: BooleanArray): IntArray {
        val owner = IntArray(size) { -1 }
        for (x in 0 until w) {
            var last = -1
            for (y in 0 until h) {
                val p = y * w + x
                if (sites[p]) last = p
                owner[p] = last
            }
            last = -1
            for (y in h - 1 downTo 0) {
                val p = y * w + x
                if (sites[p]) last = p
                if (last != -1 && (owner[p] == -1 || last - p < p - owner[p])) owner[p] = last
            }
        }
        val result = IntArray(size) { -1 }
        val centers = IntArray(w)
        val cuts = DoubleArray(w)
        for (y in 0 until h) {
            var end = -1
            val row = y * w
            fun height(x: Int): Double { val dy = owner[row + x] / w - y; return dy.toDouble() * dy + x.toDouble() * x }
            for (x in 0 until w) {
                if (owner[row + x] == -1) continue
                var cross = Double.NEGATIVE_INFINITY
                while (end >= 0) {
                    val j = centers[end]
                    cross = (height(x) - height(j)) / (2.0 * (x - j))
                    if (cross > cuts[end]) break
                    end--
                }
                end++
                centers[end] = x
                cuts[end] = if (end == 0) Double.NEGATIVE_INFINITY else cross
            }
            if (end < 0) continue
            var k = 0
            for (x in 0 until w) {
                while (k < end && cuts[k + 1] < x) k++
                result[row + x] = owner[row + centers[k]]
            }
        }
        return result
    }

    fun distance(p: Int, q: Int) = if (q < 0) Double.POSITIVE_INFINITY else hypot((p % w - q % w).toDouble(), (p / w - q / w).toDouble())

    data class Contour(val roughness: Double, val turns: Double)
    /** Moore neighbourhood trace at pixel centres, then a two-pixel polygon approximation and three-pixel turns. */
    fun contour(mask: BooleanArray, start: Int): Contour {
        if (start < 0) return Contour(1.0, 0.0)
        val dx = intArrayOf(1, 1, 0, -1, -1, -1, 0, 1)
        val dy = intArrayOf(0, 1, 1, 1, 0, -1, -1, -1)
        val path = ArrayList<Int>()
        var p = start
        var back = 4
        var first = -1
        do {
            var next = -1
            for (k in 1..8) {
                val d = (back + k) % 8
                val x = p % w + dx[d]
                val y = p / w + dy[d]
                if (x !in 0 until w || y !in 0 until h || !mask[y * w + x]) continue
                next = y * w + x
                val previous = (d + 7) % 8
                back = (0..7).first { dx[it] == dx[previous] - dx[d] && dy[it] == dy[previous] - dy[d] }
                break
            }
            if (next < 0 || (p == start && next == first)) break
            if (first < 0) first = next
            path.add(p)
            p = next
        } while (path.size.toLong() <= 8L * size)
        if (path.size < 3) return Contour(1.0, 0.0)
        path.add(start)
        val arc = DoubleArray(path.size)
        for (i in 1 until path.size) arc[i] = arc[i - 1] + distance(path[i - 1], path[i])
        val length = arc.last()
        val split = (1 until path.lastIndex).maxBy { distance(start, path[it]) }
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.add(0 to split)
        stack.add(split to path.lastIndex)
        var smooth = 0.0
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            val ax = path[a] % w
            val ay = path[a] / w
            val vx = path[b] % w - ax
            val vy = path[b] / w - ay
            val span = hypot(vx.toDouble(), vy.toDouble())
            var worst = 2.0
            var middle = -1
            for (j in a + 1 until b) {
                val err = abs((path[j] % w - ax) * vy.toDouble() - (path[j] / w - ay) * vx) / max(1.0, span)
                if (err>worst) { worst = err; middle = j }
            }
            if (middle < 0) smooth += span else { stack.add(a to middle); stack.add(middle to b) }
        }
        val roughness = if (smooth < 16) 1.0 else length / smooth
        if (length < 24) return Contour(roughness, 0.0)
        val n = max(8, round(length / 3).toInt())
        val xs = DoubleArray(n)
        val ys = DoubleArray(n)
        var at = 0
        for (i in 0 until n) {
            val t = i * length / n
            while (arc[at + 1] < t) at++
            val ratio = (t - arc[at]) / (arc[at + 1] - arc[at])
            xs[i] = path[at] % w + ratio * (path[at + 1] % w - path[at] % w)
            ys[i] = path[at] / w + ratio * (path[at + 1] / w - path[at] / w)
        }
        val turns = DoubleArray(n) { i ->
            val a = (i + n - 1) % n
            val b = (i + 1) % n
            val ux = xs[i] - xs[a]
            val uy = ys[i] - ys[a]
            val vx = xs[b] - xs[i]
            val vy = ys[b] - ys[i]
            atan2(ux * vy - uy * vx, ux * vx + uy * vy)
        }
        return Contour(roughness, turns.indices.count { i ->
            val next = turns[(i + 1) % n]
            turns[i] * next < 0 && abs(turns[i]) > .52 && abs(next) > .52
        }.toDouble() / n)
    }

    fun shape(mask: BooleanArray): Pair<Islands, Contour> {
        val islands = islands(mask)
        return islands to contour(mask, if (islands.main == 0) - 1 else islands.starts[islands.main])
    }
}
