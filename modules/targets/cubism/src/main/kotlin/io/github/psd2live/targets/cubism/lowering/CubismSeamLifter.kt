/**
 * Lifts external Cubism seam records into per-mesh DeformInfluence entries via
 * exact symbolic linear expansion.
 */
package io.github.psd2live.targets.cubism.lowering

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.IntensityModulator
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyCell
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import kotlin.math.abs

/**
 * Lifts external Cubism seam records into per-mesh independent [DeformInfluence] (`INFL`) entries
 * with 100% mathematical fidelity via exact symbolic linear expansion.
 *
 * Handles:
 * - Standard and non-complementary weights (`wA + wB != 1`)
 * - Duplicate-mesh perspective weight blends
 * - Parameter-driven dynamic intensity channels `I_t(p)`
 * - Arbitrary ordered seam chains (`G_1 -> G_2 -> ... -> G_M`), including chained dynamic intensities
 * - Source mesh local keyform deltas (`offsets`) and local BlendShapes (`shapes`)
 */
internal object CubismSeamLifter {
	private const val WEIGHT_EPS = 1e-7f

	private data class TermKey(
		val originMesh: String,
		val originVertex: Int,
		val channelIds: List<Int>,
	)

	private data class TermMeta(
		val weight: Float,
		val groupId: String?,
		val order: Int,
	)

	private data class BucketKey(
		val originMesh: String,
		val channelIds: List<Int>,
		val groupId: String?,
		val order: Int,
	)

	private data class VertexEntry(
		val targetVertex: Int,
		val originVertex: Int,
		val weight: Float,
	)

	private data class DynamicFactor(
		val track: KeyGrid<ChannelValue>?,
		val base: Float,
		val shapes: List<BlendBinding<Float>>,
	)

	fun lift(meshes: List<Mesh>, seams: List<CubismSeamRecord>): List<Mesh> {
		if (seams.isEmpty()) return meshes
		val meshById = meshes.associateBy { it.id }

		// Track dynamic intensity factors (pure grids or blended modulators) by ordinal id so TermKey has structural equality.
		val dynamicFactors = ArrayList<DynamicFactor>()

		// Symbolic state: meshId -> (vertexIndex -> mutable map of TermKey -> TermMeta).
		// Only vertices touched by at least one seam are materialized.
		val state = HashMap<String, HashMap<Int, MutableMap<TermKey, TermMeta>>>()

		fun exprOf(meshId: String, vertex: Int): MutableMap<TermKey, TermMeta> {
			val byVertex = state.getOrPut(meshId) { HashMap() }
			return byVertex.getOrPut(vertex) {
				LinkedHashMap<TermKey, TermMeta>().apply {
					put(TermKey(meshId, vertex, emptyList()), TermMeta(1f, null, -1))
				}
			}
		}

		fun mergeInto(
			target: MutableMap<TermKey, TermMeta>,
			key: TermKey,
			deltaWeight: Float,
			groupId: String?,
			order: Int,
		) {
			if (abs(deltaWeight) < WEIGHT_EPS) return
			val prev = target[key]
			if (prev == null) {
				target[key] = TermMeta(deltaWeight, groupId, order)
			} else {
				val nextWeight = prev.weight + deltaWeight
				if (abs(nextWeight) < WEIGHT_EPS) {
					target.remove(key)
				} else {
					target[key] = TermMeta(nextWeight, prev.groupId ?: groupId, if (prev.order >= 0) prev.order else order)
				}
			}
		}

		for ((seamIndex, seam) in seams.withIndex()) {
			val meshA = meshById[seam.meshA] ?: continue
			val meshB = meshById[seam.meshB] ?: continue
			val vertCountA = (meshA.geometry?.positions?.size ?: 0) / 2
			val vertCountB = (meshB.geometry?.positions?.size ?: 0) / 2
			if (vertCountA == 0 || vertCountB == 0 || seam.pairs.isEmpty()) continue

			val groupId = seam.id?.takeIf { it.isNotEmpty() } ?: "Seam_${seam.meshA}_${seam.meshB}_$seamIndex"
			val rawTrack = seam.channels[Channel.GLUE_INTENSITY]
			val constantFromTrack = rawTrack?.let { track ->
				val values = track.cells.mapNotNull { (it.form as? ChannelValue.Scalar)?.value }
				if (values.isNotEmpty() && values.all { abs(it - values[0]) < WEIGHT_EPS }) values[0] else null
			}
			val dynamicTrack = if (constantFromTrack != null) null else rawTrack
			val baseIntensity = if (dynamicTrack == null) (constantFromTrack ?: seam.intensity) else seam.intensity
			val hasShapes = seam.shapes.isNotEmpty()
			val dynamicChannelId = if (dynamicTrack != null || hasShapes) {
				dynamicFactors.add(DynamicFactor(track = dynamicTrack, base = baseIntensity, shapes = seam.shapes))
				dynamicFactors.lastIndex
			} else {
				-1
			}
			val staticIntensity = if (dynamicChannelId < 0) baseIntensity else 1f
			if (dynamicChannelId < 0 && abs(staticIntensity) < WEIGHT_EPS) continue

			for (pair in seam.pairs) {
				if (pair.vertexA !in 0 until vertCountA || pair.vertexB !in 0 until vertCountB) continue
				if (abs(pair.weightA) < WEIGHT_EPS && abs(pair.weightB) < WEIGHT_EPS) continue

				// Snapshot both sides BEFORE mutating either (Cubism simultaneous read semantics).
				val snapA = exprOf(seam.meshA, pair.vertexA).toMap()
				val snapB = exprOf(seam.meshB, pair.vertexB).toMap()

				fun applyUpdate(
					targetMesh: String,
					targetVertex: Int,
					selfSnap: Map<TermKey, TermMeta>,
					otherSnap: Map<TermKey, TermMeta>,
					weight: Float,
				) {
					if (abs(weight) < WEIGHT_EPS) return
					val next = LinkedHashMap<TermKey, TermMeta>()
					if (dynamicChannelId < 0) {
						val f = weight * staticIntensity
						val invF = 1f - f
						for ((k, meta) in selfSnap) {
							mergeInto(next, k, meta.weight * invF, meta.groupId, meta.order)
						}
						for ((k, meta) in otherSnap) {
							val g = meta.groupId ?: groupId
							val o = if (meta.order >= 0) meta.order else seamIndex
							mergeInto(next, k, meta.weight * f, g, o)
						}
					} else {
						// P_next = P_self + w * I * P_other - w * I * P_self
						for ((k, meta) in selfSnap) {
							mergeInto(next, k, meta.weight, meta.groupId, meta.order)
						}
						for ((k, meta) in otherSnap) {
							val nextCh = (k.channelIds + dynamicChannelId).sorted()
							val g = meta.groupId ?: groupId
							val o = if (meta.order >= 0) meta.order else seamIndex
							mergeInto(next, TermKey(k.originMesh, k.originVertex, nextCh), meta.weight * weight, g, o)
						}
						for ((k, meta) in selfSnap) {
							val nextCh = (k.channelIds + dynamicChannelId).sorted()
							val g = meta.groupId ?: groupId
							val o = if (meta.order >= 0) meta.order else seamIndex
							mergeInto(next, TermKey(k.originMesh, k.originVertex, nextCh), -meta.weight * weight, g, o)
						}
					}
					state.getOrPut(targetMesh) { HashMap() }[targetVertex] = next
				}

				applyUpdate(seam.meshA, pair.vertexA, snapA, snapB, pair.weightA)
				applyUpdate(seam.meshB, pair.vertexB, snapB, snapA, pair.weightB)
			}
		}

		if (state.isEmpty()) return meshes

		return meshes.map { mesh ->
			val byVertex = state[mesh.id] ?: return@map mesh
			val buckets = LinkedHashMap<BucketKey, ArrayList<VertexEntry>>()
			val sortedVertices = byVertex.keys.sorted()
			for (v in sortedVertices) {
				val terms = byVertex[v] ?: continue
				for ((key, meta) in terms) {
					if (key.originMesh == mesh.id && key.originVertex == v) continue
					if (abs(meta.weight) < WEIGHT_EPS) continue
					val bucketKey = BucketKey(
						originMesh = key.originMesh,
						channelIds = key.channelIds,
						groupId = meta.groupId,
						order = if (meta.order >= 0) meta.order else 0,
					)
					buckets.getOrPut(bucketKey) { ArrayList() }.add(VertexEntry(v, key.originVertex, meta.weight))
				}
			}
			if (buckets.isEmpty()) return@map mesh

			val lifted = ArrayList<DeformInfluence>(buckets.size)
			for ((bucketKey, allEntries) in buckets) {
				val srcMesh = meshById[bucketKey.originMesh] ?: continue
				val srcBase = srcMesh.geometry?.positions?.shared() ?: continue
				val tracks = ArrayList<KeyGrid<ChannelValue>>()
				val modulators = ArrayList<IntensityModulator>()
				for (fid in bucketKey.channelIds) {
					val f = dynamicFactors[fid]
					if (f.shapes.isNotEmpty()) {
						modulators.add(IntensityModulator(base = f.base, track = f.track, shapes = f.shapes))
					} else if (f.track != null) {
						tracks.add(f.track)
					}
				}

				// Partition into layers with unique targetVertex (handles rare multi-source-vertex on same targetVertex).
				val layers = partitionUniqueVertices(allEntries)
				for ((layerIdx, entries) in layers.withIndex()) {
					val count = entries.size
					val vertexIndices = IntArray(count)
					val weights = FloatArray(count)
					val restPositions = FloatArray(count * 2)
					val originVertices = IntArray(count)
					for (i in 0 until count) {
						val e = entries[i]
						vertexIndices[i] = e.targetVertex
						weights[i] = e.weight
						originVertices[i] = e.originVertex
						val srcIdx = e.originVertex * 2
						if (srcIdx + 1 < srcBase.size) {
							restPositions[i * 2] = srcBase[srcIdx]
							restPositions[i * 2 + 1] = srcBase[srcIdx + 1]
						}
					}
					val slicedOffsets = sliceOffsets(srcMesh.offsets, originVertices)
					val slicedShapes = sliceShapes(srcMesh.shapes, originVertices)
					val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
					val infId = bucketKey.groupId?.let { "${it}_${mesh.id}$idSuffix" }
					lifted.add(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(srcMesh.parent),
							weights = Floats.wrap(weights),
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = Ints.wrap(vertexIndices),
							intensity = 1f,
							intensityChannels = tracks,
							intensityModulators = modulators,
							sourceRestPositions = Floats.wrap(restPositions),
							localOffsets = slicedOffsets,
							localShapes = slicedShapes,
							id = infId,
							groupId = bucketKey.groupId,
							order = bucketKey.order,
						),
					)
				}
			}
			if (lifted.isEmpty()) mesh else mesh.copy(influences = mesh.influences + lifted)
		}
	}

	private fun partitionUniqueVertices(entries: List<VertexEntry>): List<List<VertexEntry>> {
		val layers = ArrayList<ArrayList<VertexEntry>>()
		val seenPerLayer = ArrayList<HashSet<Int>>()
		for (entry in entries) {
			var placed = false
			for (i in layers.indices) {
				if (seenPerLayer[i].add(entry.targetVertex)) {
					layers[i].add(entry)
					placed = true
					break
				}
			}
			if (!placed) {
				layers.add(arrayListOf(entry))
				seenPerLayer.add(hashSetOf(entry.targetVertex))
			}
		}
		return layers
	}

	private fun sliceOffsets(grid: KeyGrid<MeshOffsets>?, originVertices: IntArray): KeyGrid<MeshOffsets>? {
		if (grid == null || originVertices.isEmpty()) return null
		var anyNonZero = false
		val slicedCells = ArrayList<KeyCell<MeshOffsets>>(grid.cells.size)
		for (cell in grid.cells) {
			val srcDeltas = cell.form.deltas.shared()
			val out = FloatArray(originVertices.size * 2)
			for (i in originVertices.indices) {
				val srcIdx = originVertices[i] * 2
				if (srcIdx + 1 < srcDeltas.size) {
					val dx = srcDeltas[srcIdx]
					val dy = srcDeltas[srcIdx + 1]
					out[i * 2] = dx
					out[i * 2 + 1] = dy
					if (dx != 0f || dy != 0f) anyNonZero = true
				}
			}
			slicedCells.add(KeyCell(cell.coordinate, MeshOffsets(Floats.wrap(out))))
		}
		return if (anyNonZero) KeyGrid(grid.axes, slicedCells) else null
	}

	private fun sliceShapes(bindings: List<BlendBinding<MeshShape>>, originVertices: IntArray): List<BlendBinding<MeshShape>> {
		if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
		val result = ArrayList<BlendBinding<MeshShape>>()
		for (binding in bindings) {
			var anyNonZero = false
			val slicedShapes = binding.shapes.map { shape ->
				if (shape == null) null
				else {
					val srcDeltas = shape.deltas.shared()
					val out = FloatArray(originVertices.size * 2)
					for (i in originVertices.indices) {
						val srcIdx = originVertices[i] * 2
						if (srcIdx + 1 < srcDeltas.size) {
							val dx = srcDeltas[srcIdx]
							val dy = srcDeltas[srcIdx + 1]
							out[i * 2] = dx
							out[i * 2 + 1] = dy
							if (dx != 0f || dy != 0f) anyNonZero = true
						}
					}
					shape.copy(deltas = Floats.wrap(out))
				}
			}
			if (anyNonZero) {
				result.add(binding.copy(shapes = slicedShapes))
			}
		}
		return result
	}
}
