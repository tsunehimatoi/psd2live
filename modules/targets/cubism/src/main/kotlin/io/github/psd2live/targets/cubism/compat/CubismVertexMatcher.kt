/** Vertex position and offset/shape delta matching for Cubism seam compatibility. */
package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import kotlin.math.abs

internal class VertexDeltaMatcher private constructor(
	private val infOffsets: KeyGrid<MeshOffsets>?,
	private val meshOffsets: KeyGrid<MeshOffsets>?,
	private val matchedShapes: List<Pair<BlendBinding<MeshShape>, BlendBinding<MeshShape>>>,
	private val extraMeshShapes: List<BlendBinding<MeshShape>>,
) {
	/**
	 * Returns the summed squared offset/shape delta difference between influence entry [entryIdx]
	 * and target mesh vertex [targetVert], or [Float.NaN] if any keyform/BlendShape delta exceeds
	 * [OFFSET_MATCH_EPS].
	 */
	fun deltaErrorSq(entryIdx: Int, targetVert: Int): Float {
		var errSq = 0f
		val io = infOffsets
		val mo = meshOffsets
		if (io != null && mo != null) {
			for (c in io.cells.indices) {
				val dA = io.cells[c].form.deltas.shared()
				val dB = mo.cells[c].form.deltas.shared()
				if (entryIdx * 2 + 1 >= dA.size || targetVert * 2 + 1 >= dB.size) return Float.NaN
				val dx = dA[entryIdx * 2] - dB[targetVert * 2]
				val dy = dA[entryIdx * 2 + 1] - dB[targetVert * 2 + 1]
				if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
				errSq += dx * dx + dy * dy
			}
		} else if (io == null && mo != null) {
			for (c in mo.cells.indices) {
				val dB = mo.cells[c].form.deltas.shared()
				if (targetVert * 2 + 1 >= dB.size) continue
				val dx = dB[targetVert * 2]
				val dy = dB[targetVert * 2 + 1]
				if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
				errSq += dx * dx + dy * dy
			}
		}

		for ((bInf, bMesh) in matchedShapes) {
			for (s in bInf.shapes.indices) {
				val sA = bInf.shapes[s]
				val sB = bMesh.shapes[s]
				if (sA == null && sB == null) continue
				if (sA != null && sB != null) {
					val dA = sA.deltas.shared()
					val dB = sB.deltas.shared()
					if (entryIdx * 2 + 1 >= dA.size || targetVert * 2 + 1 >= dB.size) return Float.NaN
					val dx = dA[entryIdx * 2] - dB[targetVert * 2]
					val dy = dA[entryIdx * 2 + 1] - dB[targetVert * 2 + 1]
					if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
					errSq += dx * dx + dy * dy
				} else if (sB != null) {
					val dB = sB.deltas.shared()
					if (targetVert * 2 + 1 < dB.size) {
						val dx = dB[targetVert * 2]
						val dy = dB[targetVert * 2 + 1]
						if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
						errSq += dx * dx + dy * dy
					}
				} else if (sA != null) {
					val dA = sA.deltas.shared()
					if (entryIdx * 2 + 1 < dA.size) {
						val dx = dA[entryIdx * 2]
						val dy = dA[entryIdx * 2 + 1]
						if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
						errSq += dx * dx + dy * dy
					}
				}
			}
		}

		for (bMesh in extraMeshShapes) {
			for (sB in bMesh.shapes) {
				if (sB == null) continue
				val dB = sB.deltas.shared()
				if (targetVert * 2 + 1 >= dB.size) continue
				val dx = dB[targetVert * 2]
				val dy = dB[targetVert * 2 + 1]
				if (abs(dx) > OFFSET_MATCH_EPS || abs(dy) > OFFSET_MATCH_EPS) return Float.NaN
				errSq += dx * dx + dy * dy
			}
		}

		return errSq
	}

	companion object {
		fun create(inf: DeformInfluence, targetMesh: Mesh): VertexDeltaMatcher? {
			val io = inf.localOffsets
			val mo = targetMesh.offsets
			if (io != null) {
				if (mo == null) return null
				if (!gridStructureMatches(io, mo)) return null
			}

			val meshShapesByParam = targetMesh.shapes.associateBy { it.parameter }
			val matchedParams = HashSet<String>(inf.localShapes.size)
			val matchedShapes = ArrayList<Pair<BlendBinding<MeshShape>, BlendBinding<MeshShape>>>(inf.localShapes.size)
			for (bInf in inf.localShapes) {
				val bMesh = meshShapesByParam[bInf.parameter] ?: return null
				if (!bindingStructureMatches(bInf, bMesh)) return null
				matchedParams.add(bInf.parameter)
				matchedShapes.add(bInf to bMesh)
			}
			val extraMeshShapes = targetMesh.shapes.filter { it.parameter !in matchedParams }
			return VertexDeltaMatcher(io, mo, matchedShapes, extraMeshShapes)
		}

		private fun gridStructureMatches(a: KeyGrid<MeshOffsets>, b: KeyGrid<MeshOffsets>): Boolean {
			if (a.axes.size != b.axes.size || a.cells.size != b.cells.size) return false
			for (i in a.axes.indices) {
				val axA = a.axes[i]
				val axB = b.axes[i]
				if (axA.parameter != axB.parameter || axA.keys.size != axB.keys.size) return false
				for (k in 0 until axA.keys.size) {
					if (abs(axA.keys[k] - axB.keys[k]) > 1e-5f) return false
				}
			}
			for (c in a.cells.indices) {
				if (a.cells[c].coordinate != b.cells[c].coordinate) return false
			}
			return true
		}

		private fun bindingStructureMatches(a: BlendBinding<MeshShape>, b: BlendBinding<MeshShape>): Boolean {
			if (a.parameter != b.parameter || a.neutralIndex != b.neutralIndex) return false
			if (a.keys.size != b.keys.size || a.shapes.size != b.shapes.size) return false
			if (a.limits != b.limits) return false
			for (k in 0 until a.keys.size) {
				if (abs(a.keys[k] - b.keys[k]) > 1e-5f) return false
			}
			return true
		}
	}
}

internal data class VertexMatch(
	val vertex: Int,
	val score: Float,
)

internal fun isWithinEps(positions: FloatArray, v: Int, x: Float, y: Float): Boolean {
	if (v < 0 || v * 2 + 1 >= positions.size) return false
	val dx = positions[v * 2] - x
	val dy = positions[v * 2 + 1] - y
	return dx * dx + dy * dy <= POS_MATCH_EPS * POS_MATCH_EPS
}

internal fun findBestMatchingVertex(
	positions: FloatArray,
	x: Float,
	y: Float,
	entryIndex: Int,
	matcher: VertexDeltaMatcher,
	preferred: Set<Int>? = null,
	excluded: Set<Int>? = null,
	extraCost: ((Int) -> Float)? = null,
): VertexMatch? {
	val count = positions.size / 2
	val epsSq = POS_MATCH_EPS * POS_MATCH_EPS

	fun scan(candidates: Iterable<Int>?): VertexMatch? {
		var bestIdx = -1
		var bestScore = Float.MAX_VALUE
		fun eval(v: Int): Boolean {
			if (v !in 0 until count) return false
			if (excluded != null && v in excluded) return false
			val dx = positions[v * 2] - x
			val dy = positions[v * 2 + 1] - y
			val posDistSq = dx * dx + dy * dy
			if (posDistSq > epsSq) return false
			val deltaErrSq = matcher.deltaErrorSq(entryIndex, v)
			if (deltaErrSq.isNaN()) return false
			val extra = extraCost?.invoke(v) ?: 0f
			if (extra.isNaN()) return false
			val score = posDistSq + deltaErrSq + extra
			if (score < bestScore) {
				bestScore = score
				bestIdx = v
				if (score == 0f) return true
			}
			return false
		}
		if (candidates != null) {
			for (v in candidates) if (eval(v)) return VertexMatch(bestIdx, 0f)
		} else {
			for (v in 0 until count) if (eval(v)) return VertexMatch(bestIdx, 0f)
		}
		return if (bestIdx >= 0) VertexMatch(bestIdx, bestScore) else null
	}

	// [POS_MATCH_EPS] spans pixels under a warp, where the neighbours in a dense seam fit too. So the nearest vertex of all
	// is taken, and a preferred one where it is as near.
	val wanted = preferred?.let(::scan)
	if (wanted?.score == 0f) return wanted
	val nearest = scan(null)
	return if (wanted != null && (nearest == null || wanted.score <= nearest.score)) wanted else nearest
}

internal fun pickOriginMeshForInfluence(
	ownerMesh: Mesh,
	inf: DeformInfluence,
	activeEntries: List<Int>,
	allMeshes: List<Mesh>,
	compMeshIds: Set<String>,
	sameKeyMeshes: Set<String>,
	alreadyUsedOrigins: Set<String>,
	mutatedVertices: Map<String, Set<Int>>,
): Pair<Mesh, Map<Int, Int>>? {
	val src = inf.source as? InfluenceSource.DeformerChain ?: return null
	val baseA = ownerMesh.geometry?.positions?.shared() ?: return null
	val sparse = inf.vertexIndices.shared()
	val isSparse = sparse.isNotEmpty()
	val restA = inf.sourceRestPositions?.shared()

	var bestMesh: Mesh? = null
	var bestMap: Map<Int, Int>? = null
	var bestExact = false
	var bestRank = Int.MAX_VALUE
	var bestScore = Float.MAX_VALUE

	for (cand in allMeshes) {
		if (cand.parent != src.deformerId) continue
		val baseB = cand.geometry?.positions?.shared() ?: continue
		val matcher = VertexDeltaMatcher.create(inf, cand) ?: continue
		val candMutated = mutatedVertices[cand.id].orEmpty()

		val mapping = HashMap<Int, Int>(activeEntries.size)
		val usedVerts = HashSet<Int>(activeEntries.size)
		var totalScore = 0f
		var ok = true
		for (i in activeEntries) {
			val vA = if (isSparse) sparse[i] else i
			val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
			val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]
			val match = findBestMatchingVertex(baseB, rx, ry, entryIndex = i, matcher = matcher, excluded = usedVerts)
				?: findBestMatchingVertex(baseB, rx, ry, entryIndex = i, matcher = matcher)
			if (match == null || match.vertex in candMutated) {
				ok = false
				break
			}
			mapping[i] = match.vertex
			usedVerts.add(match.vertex)
			totalScore += match.score
		}
		if (!ok) continue

		val isSelf = cand.id == ownerMesh.id
		val alreadyUsed = cand.id in alreadyUsedOrigins
		val inSameKey = !isSelf && cand.id in sameKeyMeshes
		val inComp = !isSelf && cand.id in compMeshIds
		val rank = when {
			!alreadyUsed && inSameKey -> 0
			!alreadyUsed && inComp -> 1
			!alreadyUsed && !isSelf -> 2
			inSameKey -> 3
			inComp -> 4
			!isSelf -> 5
			else -> 6
		}
		// A seam lifted from a file holds an exact copy of its origin, which no near match outranks: under a warp
		// [POS_MATCH_EPS] spans pixels, and a layer copied beside the origin fits it too.
		val exact = totalScore == 0f
		val better = when {
			exact != bestExact -> exact
			rank != bestRank -> rank < bestRank
			else -> totalScore < bestScore
		}
		if (better) {
			bestExact = exact
			bestRank = rank
			bestScore = totalScore
			bestMesh = cand
			bestMap = mapping
		}
	}
	return if (bestMesh != null && bestMap != null) bestMesh to bestMap else null
}
