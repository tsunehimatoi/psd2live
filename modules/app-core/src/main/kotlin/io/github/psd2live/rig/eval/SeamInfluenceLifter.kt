/** Lifts cross-mesh Glue seam bindings into per-mesh DeformInfluence records via symbolic linear expansion. */
package io.github.psd2live.rig.eval

import io.github.psd2live.rig.model.BlendShapeBinding
import io.github.psd2live.rig.model.ChannelValue
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.FormChannel
import io.github.psd2live.rig.model.Glue
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.KeyableTarget
import io.github.psd2live.rig.model.KeyformCell
import io.github.psd2live.rig.model.KeyformGrid
import io.github.psd2live.rig.model.KeyformOwner
import io.github.psd2live.rig.model.MeshDeltaForm
import io.github.psd2live.rig.model.MeshForm
import io.github.psd2live.rig.model.PuppetModel
import kotlin.math.abs

/**
 * Lifts legacy cross-mesh [Glue] bindings into per-mesh independent [DeformInfluence] records
 * via exact symbolic linear expansion (zero cross-mesh vertex reads at evaluation time).
 *
 * Handles:
 * - Standard and non-complementary vertex weights (`wA + wB != 1`)
 * - Self-seams (`meshA == meshB`) without dropping either side
 * - Parameter-driven dynamic intensity channels (`FormChannel.GLUE_INTENSITY`) without double-multiplying static intensity
 * - Arbitrary ordered seam chains (`A <-> B <-> C`), including chained dynamic intensities and exact cross-terms
 * - Source mesh local keyform deltas (`geometryGrid` -> `localOffsets`) and local blend shapes (`blendShapes` -> `localShapes`)
 */
object SeamInfluenceLifter {
	private const val WEIGHT_EPS = 1e-7f

	private data class TermKey(
		val originMesh: DrawableId,
		val originVertex: Int,
		val channelIds: List<Int>,
	)

	private data class TermMeta(
		val weight: Float,
		val groupId: String?,
		val order: Int,
	)

	private data class BucketKey(
		val originMesh: DrawableId,
		val channelIds: List<Int>,
		val groupId: String?,
		val order: Int,
	)

	private data class VertexEntry(
		val targetVertex: Int,
		val originVertex: Int,
		val weight: Float,
	)

	fun liftAll(
		model: PuppetModel,
		channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
	): PuppetModel {
		if (model.glues.isEmpty()) return model
		return lift(model, model.glues, clearGlues = true, channelOverrides = channelOverrides)
	}

	fun lift(
		model: PuppetModel,
		glues: List<Glue>,
		clearGlues: Boolean = false,
		channelOverrides: Map<KeyableTarget, ChannelValue> = emptyMap(),
	): PuppetModel {
		if (glues.isEmpty()) {
			return if (clearGlues && model.glues.isNotEmpty()) model.copy(glues = emptyList()) else model
		}
		val drawableById = model.drawables.associateBy { it.id }

		// Track dynamic intensity channels by ordinal id so TermKey has structural equality.
		val dynamicChannels = ArrayList<KeyformGrid<ChannelValue>>()

		// Symbolic state: meshId -> (vertexIndex -> mutable map of TermKey -> TermMeta).
		// Only vertices touched by at least one seam are materialized.
		val state = HashMap<DrawableId, HashMap<Int, MutableMap<TermKey, TermMeta>>>()

		fun exprOf(meshId: DrawableId, vertex: Int): MutableMap<TermKey, TermMeta> {
			val byVertex = state.getOrPut(meshId) { HashMap() }
			return byVertex.getOrPut(vertex) {
				LinkedHashMap<TermKey, TermMeta>().apply {
					put(TermKey(meshId, vertex, emptyList()), TermMeta(1f, null, -1))
				}
			}
		}

		val overrides = channelOverrides.takeIf { it.isNotEmpty() }

		for ((seamIndex, glue) in glues.withIndex()) {
			val drawableA = drawableById[glue.meshA] ?: continue
			val drawableB = drawableById[glue.meshB] ?: continue
			val meshA = drawableA.mesh ?: continue
			val meshB = drawableB.mesh ?: continue
			val vertCountA = meshA.positions.size / 2
			val vertCountB = meshB.positions.size / 2
			if (vertCountA == 0 || vertCountB == 0 || glue.pairs.isEmpty()) continue

			val groupId = glue.id?.takeIf { it.isNotEmpty() } ?: "Seam_${glue.meshA.raw}_${glue.meshB.raw}_$seamIndex"
			val overrideScalar = (
				overrides?.get(KeyableTarget(KeyformOwner.Glue(glue.meshA, glue.meshB, glue.id), FormChannel.GLUE_INTENSITY))
					?: overrides?.get(KeyableTarget(KeyformOwner.Glue(glue.meshA, glue.meshB), FormChannel.GLUE_INTENSITY))
				) as? ChannelValue.Scalar

			val rawTrack = if (overrideScalar == null) glue.channelGrids[FormChannel.GLUE_INTENSITY] else null
			val constantFromTrack = rawTrack?.let { track ->
				val values = track.cells.mapNotNull { (it.form as? ChannelValue.Scalar)?.value }
				if (values.isNotEmpty() && values.all { abs(it - values[0]) < WEIGHT_EPS }) values[0] else null
			}
			val dynamicTrack = if (constantFromTrack != null) null else rawTrack
			val dynamicChannelId = if (dynamicTrack != null) {
				val existing = dynamicChannels.indexOf(dynamicTrack)
				if (existing >= 0) existing else {
					dynamicChannels.add(dynamicTrack)
					dynamicChannels.lastIndex
				}
			} else {
				-1
			}
			val staticIntensity = when {
				overrideScalar != null -> overrideScalar.value
				dynamicTrack != null -> 1f
				constantFromTrack != null -> constantFromTrack
				else -> glue.intensity
			}
			if (dynamicChannelId < 0 && abs(staticIntensity) < WEIGHT_EPS) continue

			for (pair in glue.pairs) {
				if (pair.indexA !in 0 until vertCountA || pair.indexB !in 0 until vertCountB) continue
				if (abs(pair.weightA) < WEIGHT_EPS && abs(pair.weightB) < WEIGHT_EPS) continue

				// Snapshot both sides BEFORE mutating either (simultaneous read semantics, also safe for meshA == meshB).
				val snapA = exprOf(glue.meshA, pair.indexA).toMap()
				val snapB = exprOf(glue.meshB, pair.indexB).toMap()

				fun applyUpdate(
					targetMesh: DrawableId,
					targetVertex: Int,
					selfSnap: Map<TermKey, TermMeta>,
					otherSnap: Map<TermKey, TermMeta>,
					weight: Float,
				) {
					if (abs(weight) < WEIGHT_EPS) return
					val next = LinkedHashMap<TermKey, TermMeta>()
					if (dynamicChannelId < 0) {
						val f = weight * staticIntensity
						mergeTerms(next, selfSnap, 1f - f, -1, null, -1)
						mergeTerms(next, otherSnap, f, -1, groupId, seamIndex)
					} else {
						// P_next = P_self + w * I * P_other - w * I * P_self
						mergeTerms(next, selfSnap, 1f, -1, null, -1)
						mergeTerms(next, otherSnap, weight, dynamicChannelId, groupId, seamIndex)
						mergeTerms(next, selfSnap, -weight, dynamicChannelId, groupId, seamIndex)
					}
					state.getOrPut(targetMesh) { HashMap() }[targetVertex] = next
				}

				applyUpdate(glue.meshA, pair.indexA, snapA, snapB, pair.weightA)
				applyUpdate(glue.meshB, pair.indexB, snapB, snapA, pair.weightB)
			}
		}

		if (state.isEmpty()) {
			return if (clearGlues && model.glues.isNotEmpty()) model.copy(glues = emptyList()) else model
		}

		val updatedDrawables = model.drawables.map { drawable ->
			val byVertex = state[drawable.id] ?: return@map drawable
			val buckets = LinkedHashMap<BucketKey, ArrayList<VertexEntry>>()
			val sortedVertices = byVertex.keys.sorted()
			for (v in sortedVertices) {
				val terms = byVertex[v] ?: continue
				for ((key, meta) in terms) {
					if (key.originMesh == drawable.id && key.originVertex == v) continue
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
			if (buckets.isEmpty()) return@map drawable

			val lifted = ArrayList<DeformInfluence>(buckets.size)
			var bucketOrdinal = 0
			for ((bucketKey, allEntries) in buckets) {
				val srcDrawable = drawableById[bucketKey.originMesh] ?: continue
				val srcBase = srcDrawable.mesh?.positions ?: continue
				val tracks = bucketKey.channelIds.map { dynamicChannels[it] }

				// Partition into layers with unique targetVertex (handles multi-source-vertex on same targetVertex).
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
					val slicedOffsets = sliceOffsets(srcDrawable.geometryGrid, originVertices)
					val slicedShapes = sliceShapes(srcDrawable.blendShapes, originVertices)
					val idSuffix = if (layerIdx == 0) "" else "_$layerIdx"
					val stem = bucketKey.groupId ?: "seam"
					val infId = "infl:$stem:${drawable.id.raw}:${bucketKey.originMesh.raw}:$bucketOrdinal$idSuffix"
					lifted.add(
						DeformInfluence(
							source = InfluenceSource.DeformerChain(srcDrawable.parentDeformerId),
							weights = weights,
							blendMode = InfluenceBlendMode.WEIGHTED_SUM,
							vertexIndices = vertexIndices,
							intensity = 1f,
							intensityChannels = tracks,
							sourceRestPositions = restPositions,
							localOffsets = slicedOffsets,
							localShapes = slicedShapes,
							id = infId,
							groupId = bucketKey.groupId,
							order = bucketKey.order,
						),
					)
				}
				bucketOrdinal++
			}
			if (lifted.isEmpty()) {
				drawable
			} else {
				val liftedIds = lifted.mapNotNullTo(HashSet()) { it.id }
				val kept = drawable.influences.filterNot { it.id != null && it.id in liftedIds }
				drawable.copy(influences = kept + lifted)
			}
		}

		return model.copy(
			drawables = updatedDrawables,
			glues = if (clearGlues) emptyList() else model.glues,
		)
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

	private fun mergeInto(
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
				target[key] = TermMeta(
					weight = nextWeight,
					groupId = prev.groupId ?: groupId,
					order = if (prev.order >= 0) prev.order else order,
				)
			}
		}
	}

	private fun mergeTerms(
		target: MutableMap<TermKey, TermMeta>,
		snap: Map<TermKey, TermMeta>,
		scale: Float,
		dynamicChannelId: Int,
		fallbackGroupId: String?,
		fallbackOrder: Int,
	) {
		for ((k, meta) in snap) {
			val key = if (dynamicChannelId >= 0) TermKey(k.originMesh, k.originVertex, (k.channelIds + dynamicChannelId).sorted()) else k
			val g = if (fallbackGroupId != null) meta.groupId ?: fallbackGroupId else meta.groupId
			val o = if (fallbackOrder >= 0 && meta.order < 0) fallbackOrder else meta.order
			mergeInto(target, key, meta.weight * scale, g, o)
		}
	}

	private fun sliceDeltas(srcDeltas: FloatArray, originVertices: IntArray, nonZero: BooleanArray): FloatArray {
		val out = FloatArray(originVertices.size * 2)
		for (i in originVertices.indices) {
			val srcIdx = originVertices[i] * 2
			if (srcIdx + 1 < srcDeltas.size) {
				val dx = srcDeltas[srcIdx]
				val dy = srcDeltas[srcIdx + 1]
				out[i * 2] = dx
				out[i * 2 + 1] = dy
				if (dx != 0f || dy != 0f) nonZero[0] = true
			}
		}
		return out
	}

	private fun sliceOffsets(grid: KeyformGrid<MeshDeltaForm>?, originVertices: IntArray): KeyformGrid<MeshDeltaForm>? {
		if (grid == null || originVertices.isEmpty()) return null
		val nonZero = BooleanArray(1)
		val slicedCells = ArrayList<KeyformCell<MeshDeltaForm>>(grid.cells.size)
		for (cell in grid.cells) {
			slicedCells.add(KeyformCell(cell.coordinate, MeshDeltaForm(sliceDeltas(cell.form.positionDeltas, originVertices, nonZero))))
		}
		return if (nonZero[0]) KeyformGrid(grid.axes, slicedCells) else null
	}

	private fun sliceShapes(bindings: List<BlendShapeBinding<MeshForm>>, originVertices: IntArray): List<BlendShapeBinding<MeshForm>> {
		if (bindings.isEmpty() || originVertices.isEmpty()) return emptyList()
		val result = ArrayList<BlendShapeBinding<MeshForm>>()
		for (binding in bindings) {
			val nonZero = BooleanArray(1)
			val slicedForms = binding.forms.map { form ->
				form?.let {
					MeshForm(
						positionDeltas = sliceDeltas(it.positionDeltas, originVertices, nonZero),
						drawOrder = it.drawOrder,
						opacity = it.opacity,
						multiplyColor = it.multiplyColor,
						screenColor = it.screenColor,
					)
				}
			}
			if (nonZero[0]) {
				result.add(binding.copy(forms = slicedForms))
			}
		}
		return result
	}
}
