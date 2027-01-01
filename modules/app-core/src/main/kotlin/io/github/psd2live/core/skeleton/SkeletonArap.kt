/** 2D vertex-spokes ARAP solver with RCM envelope Cholesky factorization and flip-avoiding line search. */
package io.github.psd2live.core

import kotlin.math.abs
import kotlin.math.hypot

/**
 * 2D vertex-spokes ARAP, Sorkine & Alexa (2007), equations 3, 6 and 9.
 * https://igl.ethz.ch/projects/ARAP/arap_web.pdf
 * The joint band is free; rigid skin regions are Dirichlet handles. The topology and cotangent
 * Laplacian are reused for every bake sample. Local rotations use the closed-form 2D polar fit.
 *
 * The global SPD system (the free vertices' Laplacian plus the pose's guide penalty on its diagonal) is the
 * same for every local/global iteration of one solve and for both axes, so each solve factors it once, by an
 * envelope (skyline) Cholesky factorization in reverse Cuthill-McKee order (George & Liu, Computer Solution of
 * Large Sparse Positive Definite Systems, 1981, chapters 4 and 5), and every global step is two triangular
 * solves. The order and the envelope depend only on the mesh and the free set, so they are found once per
 * mesh. [factored] false solves with diagonally preconditioned conjugate gradients instead, the reference the
 * factorization is checked against.
 */
class SkeletonArap(private val rest: FloatArray, private val triangles: IntArray, movable: BooleanArray,
							private val factored: Boolean = true) {
	private class Edge(val a: Int, val b: Int, val weight: Double)
	private val count = rest.size / 2
	private val edges: List<Edge>
	private val free = movable.copyOf()
	private val diagonal = DoubleArray(count)
	// The edges as arrays, with each edge's rest vector, read by every iteration.
	private val edgeA: IntArray
	private val edgeB: IntArray
	private val edgeWeight: DoubleArray
	private val edgeX: DoubleArray
	private val edgeY: DoubleArray
	/** The order and envelope of the free system, and the weights of its off-diagonal entries in [Envelope]'s link order. */
	private val envelope: Envelope?
	private val linkWeights: DoubleArray
	private val freeVertices: IntArray
	private val solveEdges: IntArray
	private val rotationVertices: IntArray
	private val rotationEdges: IntArray
	private val movingFaces: IntArray
	private val signedRestAreas: DoubleArray

	init {
		val weights = HashMap<Long, Double>()
		fun add(a: Int, b: Int, opposite: Int) {
			val ux = (rest[a * 2] - rest[opposite * 2]).toDouble()
			val uy = (rest[a * 2 + 1] - rest[opposite * 2 + 1]).toDouble()
			val vx = (rest[b * 2] - rest[opposite * 2]).toDouble()
			val vy = (rest[b * 2 + 1] - rest[opposite * 2 + 1]).toDouble()
			val area = abs(ux * vy - uy * vx)
			val key = minOf(a, b).toLong() shl 32 or maxOf(a, b).toLong()
			weights[key] = (weights[key] ?: 0.0) + if (area > 1e-8) (ux * vx + uy * vy) / (2.0 * area) else 0.0
		}
		for (i in triangles.indices step 3) {
			val a = triangles[i]; val b = triangles[i + 1]; val c = triangles[i + 2]
			add(a, b, c); add(b, c, a); add(c, a, b)
		}
		// Non-Delaunay/degenerate input can have nonpositive edge weights. Positive weights keep
		// the local energy and global system well defined without changing the artwork's topology.
		edges = weights.map { (key, weight) -> Edge((key ushr 32).toInt(), key.toInt(), weight.coerceAtLeast(1e-6)) }
		val neighbors = Array(count) { ArrayList<Int>() }
		for (e in edges) {
			diagonal[e.a] += e.weight; diagonal[e.b] += e.weight
			neighbors[e.a] += e.b; neighbors[e.b] += e.a
		}
		val seen = BooleanArray(count)
		for (start in 0 until count) if (!seen[start]) {
			val component = ArrayList<Int>()
			component += start; seen[start] = true
			var i = 0
			while (i < component.size) for (next in neighbors[component[i++]]) if (!seen[next]) {
				seen[next] = true; component += next
			}
			// An island with no rigid region has no positional constraints. Keep its skinning result
			// rather than inventing an attachment or solving a singular translation mode.
			if (component.all { free[it] }) for (vertex in component) free[vertex] = false
		}
		edgeA = IntArray(edges.size) { edges[it].a }
		edgeB = IntArray(edges.size) { edges[it].b }
		edgeWeight = DoubleArray(edges.size) { edges[it].weight }
		edgeX = DoubleArray(edges.size) { (rest[edges[it].a * 2] - rest[edges[it].b * 2]).toDouble() }
		edgeY = DoubleArray(edges.size) { (rest[edges[it].a * 2 + 1] - rest[edges[it].b * 2 + 1]).toDouble() }
		// Only the free rows are solved. Their RHS uses the rotations one edge away, and
		// those rotations need all incident edges, in the original accumulation order.
		freeVertices = free.indices.filter { free[it] }.toIntArray()
		solveEdges = edges.indices.filter { free[edgeA[it]] || free[edgeB[it]] }.toIntArray()
		val rotates = free.copyOf()
		for (edge in solveEdges) {
			rotates[edgeA[edge]] = true
			rotates[edgeB[edge]] = true
		}
		rotationVertices = rotates.indices.filter { rotates[it] }.toIntArray()
		rotationEdges = edges.indices.filter { rotates[edgeA[it]] || rotates[edgeB[it]] }.toIntArray()
		movingFaces = (triangles.indices step 3).filter { free[triangles[it]] || free[triangles[it + 1]] || free[triangles[it + 2]] }.toIntArray()
        signedRestAreas = DoubleArray(movingFaces.size) { face ->
            val i = movingFaces[face]
            val a = triangles[i] * 2
            val b = triangles[i + 1] * 2
            val c = triangles[i + 2] * 2
            (rest[b] - rest[a]).toDouble() * (rest[c + 1] - rest[a + 1]) -
                (rest[b + 1] - rest[a + 1]).toDouble() * (rest[c] - rest[a])
        }
		val links = edges.filter { free[it.a] && free[it.b] }
		linkWeights = DoubleArray(links.size) { links[it].weight }
		envelope = if (factored && free.any { it }) Envelope(count, free, links.map { it.a to it.b }) else null
	}

	/**
	 * The free vertices in reverse Cuthill-McKee order and the envelope of the system's lower triangle in that
	 * order: row k holds columns first[k]..k, packed from offset[k].
	 */
	private class Envelope(count: Int, free: BooleanArray, links: List<Pair<Int, Int>>) {
		val order: IntArray
		private val first: IntArray
		private val offset: IntArray
		private val size: Int
		private val linkSlot: IntArray
		private val columns: Array<IntArray>
		private val below: Array<IntArray>

		init {
			val neighbors = Array(count) { ArrayList<Int>() }
			for ((a, b) in links) { neighbors[a] += b; neighbors[b] += a }
			val degree = IntArray(count) { neighbors[it].size }
			for (list in neighbors) list.sortWith(compareBy<Int> { degree[it] }.thenBy { it })
			val visited = BooleanArray(count)
			val sequence = ArrayList<Int>()
			// Each component breadth first from a vertex of least degree, neighbours by increasing degree, reversed.
			val starts = (0 until count).filter { free[it] }.sortedWith(compareBy<Int> { degree[it] }.thenBy { it })
			for (start in starts) if (!visited[start]) {
				val component = ArrayList<Int>()
				component += start; visited[start] = true
				var i = 0
				while (i < component.size) for (next in neighbors[component[i++]]) if (!visited[next]) { visited[next] = true; component += next }
				sequence += component.asReversed()
			}
			order = sequence.toIntArray()
			val position = IntArray(count) { -1 }
			for ((k, vertex) in order.withIndex()) position[vertex] = k
			first = IntArray(order.size) { k -> minOf(k, neighbors[order[k]].minOfOrNull { position[it] } ?: k) }
			offset = IntArray(order.size)
			var total = 0
			for (k in order.indices) { offset[k] = total - first[k]; total += k - first[k] + 1 }
			size = total
			linkSlot = IntArray(links.size) {
				val a = position[links[it].first]; val b = position[links[it].second]
				offset[maxOf(a, b)] + minOf(a, b)
			}
			// Symbolic Cholesky fill: eliminating a column connects its remaining neighbours.
			// Reuse these nonzero locations for all poses of this topology.
			val graph = Array(order.size) { java.util.TreeSet<Int>() }
			for ((a, b) in links) {
				val x = position[a]
				val y = position[b]
				graph[minOf(x, y)].add(maxOf(x, y))
			}
			val lower = Array(order.size) { ArrayList<Int>() }
			below = Array(order.size) { i ->
				val rows = graph[i].toIntArray()
				for ((index, row) in rows.withIndex()) {
					lower[row].add(i)
					for (j in index + 1 until rows.size) graph[row].add(rows[j])
				}
				rows
			}
			columns = Array(order.size) { lower[it].toIntArray() }
		}

		/** The Cholesky factor of the system with [diagonal] (by vertex) and the links' -[weights], or null when it is not positive definite. */
		fun factor(diagonal: (Int) -> Double, weights: DoubleArray): DoubleArray? {
			val l = DoubleArray(size)
			for (k in order.indices) l[offset[k] + k] = diagonal(order[k])
			for (i in weights.indices) l[linkSlot[i]] -= weights[i]
			for (i in order.indices) {
				val iDiagonal = offset[i] + i
				val pivot = l[iDiagonal]
				if (!(pivot > 1e-300)) return null
				val root = kotlin.math.sqrt(pivot)
				l[iDiagonal] = root
				val rows = below[i]
				for (row in rows) l[offset[row] + i] /= root
				for ((index, row) in rows.withIndex()) {
					val base = offset[row]
					val factor = l[base + i]
					for (j in 0..index) {
						val col = rows[j]
						l[base + col] -= factor * l[offset[col] + i]
					}
				}
			}
			// The same positive pivots scale both axes in every local/global iteration.
			for (i in order.indices) {
				val at = offset[i] + i
				l[at] = 1.0 / l[at]
			}
			return l
		}

		/** Solve both coordinates against the same factor, visiting its packed rows once. */
		fun solve(l: DoubleArray, bx: DoubleArray, by: DoubleArray, x: DoubleArray, y: DoubleArray,
		          sx: DoubleArray, sy: DoubleArray) {
			for (i in order.indices) {
				val row = offset[i]
				var tx = bx[order[i]]
				var ty = by[order[i]]
				for (k in columns[i]) {
					val coefficient = l[row + k]
					tx -= coefficient * sx[k]
					ty -= coefficient * sy[k]
				}
				sx[i] = tx * l[row + i]
				sy[i] = ty * l[row + i]
			}
			for (i in order.indices.reversed()) {
				val row = offset[i]
				val tx = sx[i] * l[row + i]
				val ty = sy[i] * l[row + i]
				x[order[i]] = tx
				y[order[i]] = ty
				for (k in columns[i]) {
					val coefficient = l[row + k]
					sx[k] -= coefficient * tx
					sy[k] -= coefficient * ty
				}
			}
		}
	}

	fun solve(target: FloatArray, seed: FloatArray = target, guide: FloatArray = seed, guideWeights: DoubleArray = DoubleArray(count), folding: BooleanArray = BooleanArray(count)): FloatArray {
		if (freeVertices.isEmpty()) return target
		val penalty = DoubleArray(count) { if (free[it]) diagonal[it] * guideWeights[it] else 0.0 }
		val x = DoubleArray(count) { (if (free[it]) seed else target)[it * 2].toDouble() }
		val y = DoubleArray(count) { (if (free[it]) seed else target)[it * 2 + 1].toDouble() }
		val c = DoubleArray(count)
		val s = DoubleArray(count)
		val signedCos = DoubleArray(count)
		val signedSin = DoubleArray(count)
		val dot = DoubleArray(count)
		val cross = DoubleArray(count)
		val mirrorDot = DoubleArray(count)
		val mirrorCross = DoubleArray(count)
		val bx = DoubleArray(count)
		val by = DoubleArray(count)
		val nextX = x.copyOf()
		val nextY = y.copyOf()
		val factor = envelope?.factor({ diagonal[it] + penalty[it] }, linkWeights)
		val sx = DoubleArray(envelope?.order?.size ?: 0)
		val sy = DoubleArray(sx.size)
		repeat(30) {
			for (v in rotationVertices) {
                dot[v] = 0.0
                cross[v] = 0.0
                mirrorDot[v] = 0.0
                mirrorCross[v] = 0.0
            }
            for (v in freeVertices) {
                bx[v] = 0.0
                by[v] = 0.0
            }
			for (e in rotationEdges) {
				val a = edgeA[e]; val b = edgeB[e]; val weight = edgeWeight[e]
				val rx = edgeX[e]; val ry = edgeY[e]
				val dx = x[a] - x[b]; val dy = y[a] - y[b]
				val d = weight * (rx * dx + ry * dy)
				val t = weight * (rx * dy - ry * dx)
				dot[a] += d; dot[b] += d; cross[a] += t; cross[b] += t
                if (folding[a] || folding[b]) {
                    val md = weight * (rx * dx - ry * dy)
                    val mt = weight * (ry * dx + rx * dy)
                    mirrorDot[a] += md
                    mirrorDot[b] += md
                    mirrorCross[a] += mt
                    mirrorCross[b] += mt
                }
			}
			for (i in rotationVertices) {
				val rotationLength = norm(dot[i], cross[i])
				val reflectionLength = if (folding[i]) norm(mirrorDot[i], mirrorCross[i]) else 0.0
				// Orthogonal Procrustes in O(2), restricted to intentional folding. Merely
				// disabling the area gate leaves the SO(2) fit fighting reflected material,
				// introducing opposing rotations and wrinkles around the contact line.
				val reflected = folding[i] && reflectionLength > rotationLength + 1e-10
				val length = if (reflected) reflectionLength else rotationLength
				if (length > 1e-12) {
					val reciprocal = 1.0 / length
					c[i] = (if (reflected) mirrorDot[i] else dot[i]) * reciprocal
					s[i] = (if (reflected) mirrorCross[i] else cross[i]) * reciprocal
				} else {
					c[i] = 1.0
					s[i] = 0.0
				}
				signedCos[i] = if (reflected) -c[i] else c[i]
				signedSin[i] = if (reflected) -s[i] else s[i]
			}
			for (e in solveEdges) {
				val a = edgeA[e]; val b = edgeB[e]; val weight = edgeWeight[e]
				val rx = edgeX[e]; val ry = edgeY[e]
				val dx = weight * 0.5 * ((c[a] + c[b]) * rx - (signedSin[a] + signedSin[b]) * ry)
				val dy = weight * 0.5 * ((s[a] + s[b]) * rx + (signedCos[a] + signedCos[b]) * ry)
				bx[a] += dx; bx[b] -= dx; by[a] += dy; by[b] -= dy
				if (!free[b]) { bx[a] += weight * x[b]; by[a] += weight * y[b] }
				if (!free[a]) { bx[b] += weight * x[a]; by[b] += weight * y[a] }
			}
			for (i in freeVertices) {
				bx[i] += penalty[i] * guide[i * 2]; by[i] += penalty[i] * guide[i * 2 + 1]
			}
			if (factor == null) for (v in freeVertices) {
                nextX[v] = x[v]
                nextY[v] = y[v]
            }
			if (factor != null) envelope.solve(factor, bx, by, nextX, nextY, sx, sy)
			else { global(nextX, bx, penalty); global(nextY, by, penalty) }
			val step = safeStep(x, y, nextX, nextY, folding)
			var change = 0.0
			for (i in freeVertices) {
				val dx = step * (nextX[i] - x[i]); val dy = step * (nextY[i] - y[i])
				x[i] += dx; y[i] += dy; change = maxOf(change, abs(dx), abs(dy))
			}
			if (change < 1e-4) return pack(x, y)
		}
		return pack(x, y)
	}

	// Underflow here is below the solver's 1e-12 identity threshold.
	private fun norm(x: Double, y: Double): Double {
		val squared = x * x + y * y
		return if (squared.isInfinite()) hypot(x, y) else kotlin.math.sqrt(squared)
	}

	private fun pack(x: DoubleArray, y: DoubleArray) = FloatArray(rest.size) { if (it % 2 == 0) x[it / 2].toFloat() else y[it / 2].toFloat() }

	/** libigl's flip-avoiding line-search principle: cap the step before the first area zero.
	 * https://libigl.github.io/dox/flip__avoiding__line__search_8h.html
	 * The fixed-rotation ARAP global energy is quadratic, so a capped descent to its minimizer
	 * also decreases that energy. Keep a small area margin for float keyform storage.
	 */
	private fun safeStep(x: DoubleArray, y: DoubleArray, nx: DoubleArray, ny: DoubleArray, folding: BooleanArray): Double {
		var step = 1.0
		for (face in movingFaces.indices) {
			val i = movingFaces[face]
			val a = triangles[i]; val b = triangles[i + 1]; val c = triangles[i + 2]
			// Include faces bridging the fold and its transition. Even one contact vertex
			// can cross an adjacent face during overlap; requiring two prevented closure
			// and capped the global solve for every vertex, pushing the joint open again.
			if (folding[a] || folding[b] || folding[c]) continue
			val ux = x[b] - x[a]; val uy = y[b] - y[a]; val vx = x[c] - x[a]; val vy = y[c] - y[a]
			val dux = nx[b] - nx[a] - ux; val duy = ny[b] - ny[a] - uy
			val dvx = nx[c] - nx[a] - vx; val dvy = ny[c] - ny[a] - vy
			val restArea = signedRestAreas[face]
			if (abs(restArea) < 1e-8) continue
			val sign = if (restArea > 0) 1.0 else -1.0
			val q = sign * (dux * dvy - duy * dvx)
			val l = sign * (ux * dvy + dux * vy - uy * dvx - duy * vx)
			val constant = sign * (ux * vy - uy * vx) - abs(restArea) * 0.01
			if (q >= 0.0 && l >= 0.0) continue
			if (constant <= 0.0) continue // a pre-existing invalid seed is not repaired by line search
			fun cap(root: Double) { if (root > 0.0) step = minOf(step, root * 0.8) }
			if (abs(q) < 1e-12) { if (l < 0.0) cap(-constant / l) } else {
				val discriminant = l * l - 4.0 * q * constant
				if (discriminant >= 0.0) {
					val numerator = -0.5 * (l + Math.copySign(kotlin.math.sqrt(discriminant), l))
					cap(numerator / q)
					if (abs(numerator) > 1e-20) cap(constant / numerator)
				}
			}
		}
		return step.coerceIn(0.0, 1.0)
	}

	private fun multiply(input: DoubleArray, out: DoubleArray, penalty: DoubleArray) {
		for (i in 0 until count) out[i] = if (free[i]) (diagonal[i] + penalty[i]) * input[i] else 0.0
		for (e in edges) if (free[e.a] && free[e.b]) {
			out[e.a] -= e.weight * input[e.b]; out[e.b] -= e.weight * input[e.a]
		}
	}

	private fun global(position: DoubleArray, rhs: DoubleArray, penalty: DoubleArray) {
		val product = DoubleArray(count)
		multiply(position, product, penalty)
		val r = DoubleArray(count) { if (free[it]) rhs[it] - product[it] else 0.0 }
		val z = DoubleArray(count) { if (free[it]) r[it] / (diagonal[it] + penalty[it]) else 0.0 }
		val direction = z.copyOf()
		fun dot(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { a[it] * b[it] }
		var rz = dot(r, z)
		for (iteration in 0 until minOf(count * 2, 200)) {
			if (rz < 1e-12) break
			multiply(direction, product, penalty)
			val denominator = dot(direction, product)
			if (denominator <= 1e-20) break
			val alpha = rz / denominator
			for (i in 0 until count) if (free[i]) {
				position[i] += alpha * direction[i]; r[i] -= alpha * product[i]; z[i] = r[i] / (diagonal[i] + penalty[i])
			}
			val next = dot(r, z)
			val beta = next / rz
			for (i in 0 until count) direction[i] = z[i] + beta * direction[i]
			rz = next
		}
	}
}
