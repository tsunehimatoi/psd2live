/** Compatibility lowering that translates DeformInfluence bindings into Cubism seam records. */
package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.BlendBinding
import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.RuntimeFeature
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceBakeFallback
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceStrategy
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.lowering.LoweredInfluences
import kotlin.math.abs

internal const val POS_MATCH_EPS = 1e-3f
internal const val OFFSET_MATCH_EPS = 1e-3f
internal const val WEIGHT_EPS = 1e-7f
internal const val SOLVE_TOL = 1e-3f

internal data class DynamicIntensity(
	val track: KeyGrid<ChannelValue>?,
	val base: Float,
	val shapes: List<BlendBinding<Float>>,
)

internal data class IndexedInfluence(
	val mesh: Mesh,
	val influenceIndex: Int,
	val influence: DeformInfluence,
)

internal data class SeamKey(
	val order: Int,
	val groupId: String,
) : Comparable<SeamKey> {
	override fun compareTo(other: SeamKey): Int {
		val cmp = order.compareTo(other.order)
		return if (cmp != 0) cmp else groupId.compareTo(other.groupId)
	}
}

/**
 * Isolated, cleanly removable compatibility translator for `:targets:cubism`.
 *
 * Translates per-mesh independent [DeformInfluence] (`INFL`, `WEIGHTED_SUM`) bindings back into
 * Cubism-private [CubismSeamRecord]s for 99.9%+ round-trip fidelity (AC-1):
 * 1. Exact 1:1 reciprocal pairing of disjoint 2-mesh seams (zero proxy meshes) when two meshes
 *    share a `(order, groupId)` and matching rest/offset/shape/deformer/intensity metadata.
 * 2. Exact symbolic unwinding of chained and multi-dynamic grouped seams by `(order, groupId)`
 *    (supporting arbitrary static/dynamic chains, shared tracks, and omitted partners via chained
 *    hidden proxies), verified via exact forward simulation before committing.
 * 3. Exact one-way pairing when a single mesh's influence matches an unmutated partner mesh.
 * 4. Exact hidden-proxy (`opacity = 0f`, `drawOrder = 0f`) sequential affine factorization for
 *    arbitrary multi-source or user-authored `INFL` bindings (dynamic stages ordered before static).
 * 5. Automatic per-mesh fallback to [CubismInfluenceBakeFallback] only when exact seam
 *    factorization is impossible.
 *
 * Deleting this package leaves the entire project compiling cleanly and falling back to
 * [CubismInfluenceBakeFallback] (AC-3).
 */
internal class CubismInfluenceCompat : CubismInfluenceStrategy {
	private fun dynamicFactorCount(inf: DeformInfluence): Int =
		inf.intensityChannels.size + inf.intensityModulators.size

	private fun isDynamicInfluence(inf: DeformInfluence): Boolean =
		inf.intensityChannels.isNotEmpty() || inf.intensityModulators.isNotEmpty()

	override fun lower(ir: RigIR, target: RuntimeTarget, notices: MutableList<ExportNotice>): LoweredInfluences {
		val seams = ArrayList<CubismSeamRecord>()
		val consumed = HashSet<Pair<String, Int>>() // (meshId, influenceIndex)
		val mutatedVertices = HashMap<String, HashSet<Int>>() // per-mesh vertices already modified by an emitted seam
		val proxyMeshes = ArrayList<Mesh>()
		val extraBindings = HashMap<String, Int>()
		val fallbackMeshIds = HashSet<String>()

		// Carry any legacy glues through first if a caller passed them.
		for (legacy in ir.glues) {
			val seam = CubismSeamRecord.fromLegacyGlue(legacy)
			seams.add(seam)
			val setA = mutatedVertices.getOrPut(seam.meshA) { HashSet() }
			val setB = mutatedVertices.getOrPut(seam.meshB) { HashSet() }
			for (p in seam.pairs) {
				if (abs(p.weightA) >= WEIGHT_EPS) setA.add(p.vertexA)
				if (abs(p.weightB) >= WEIGHT_EPS) setB.add(p.vertexB)
			}
		}

		// Collect all WEIGHTED_SUM DeformerChain influences.
		val allDeformerInfluences = ArrayList<IndexedInfluence>()
		for (mesh in ir.meshes) {
			for ((idx, inf) in mesh.influences.withIndex()) {
				if (inf.blendMode == InfluenceBlendMode.WEIGHTED_SUM && inf.source is InfluenceSource.DeformerChain) {
					allDeformerInfluences.add(IndexedInfluence(mesh, idx, inf))
				}
			}
		}

		val byMeshAll = allDeformerInfluences.groupBy { it.mesh.id }
		val touchedByIndex = HashMap<Pair<String, Int>, Set<Int>>(allDeformerInfluences.size)
		for (item in allDeformerInfluences) {
			touchedByIndex[item.mesh.id to item.influenceIndex] = touchedVertices(item.mesh, item.influence)
		}
		fun hasVertexOverlapWithOther(item: IndexedInfluence): Boolean {
			val mine = touchedByIndex[item.mesh.id to item.influenceIndex].orEmpty()
			if (mine.isEmpty()) return false
			val already = mutatedVertices[item.mesh.id]
			if (already != null && mine.any { it in already }) return true
			for (other in byMeshAll[item.mesh.id].orEmpty()) {
				if (other.influenceIndex == item.influenceIndex) continue
				val otherVerts = touchedByIndex[other.mesh.id to other.influenceIndex].orEmpty()
				if (mine.any { it in otherVerts }) return true
			}
			return false
		}

		// Step 1: Group by (order, groupId) to reconstruct exact 1:1 reciprocal disjoint seams.
		val bySeamKey = allDeformerInfluences
			.filter { it.influence.groupId != null }
			.groupBy { SeamKey(it.influence.order, it.influence.groupId!!) }
			.entries
			.sortedBy { it.key }

		for ((seamKey, members) in bySeamKey) {
			val distinctMeshes = members.map { it.mesh.id }.distinct()
			if (distinctMeshes.size == 2 && members.size == 2) {
				val a = members[0]
				val b = members[1]
				val pairKeyA = a.mesh.id to a.influenceIndex
				val pairKeyB = b.mesh.id to b.influenceIndex
				if (pairKeyA in consumed || pairKeyB in consumed) continue
				if (hasVertexOverlapWithOther(a) || hasVertexOverlapWithOther(b)) continue
				if (dynamicFactorCount(a.influence) > 1 || dynamicFactorCount(b.influence) > 1) continue
				val seam = tryPairReciprocal(seamKey.groupId, a.mesh, a.influence, b.mesh, b.influence)
				if (seam != null) {
					seams.add(seam)
					consumed.add(pairKeyA)
					consumed.add(pairKeyB)
					mutatedVertices.getOrPut(a.mesh.id) { HashSet() }.addAll(touchedByIndex[pairKeyA].orEmpty())
					mutatedVertices.getOrPut(b.mesh.id) { HashSet() }.addAll(touchedByIndex[pairKeyB].orEmpty())
				}
			}
		}

		val existingMeshIds = ir.meshes.mapTo(HashSet()) { it.id }
		val fallbackPage = ir.meshes.firstOrNull { it.page >= 0 }?.page
			?: ir.textures.bindings.values.firstOrNull()
			?: 0

		// Step 1.5: Exact symbolic reconstruction of remaining chained / multi-dynamic grouped seams.
		val remainingGrouped = allDeformerInfluences.filter {
			it.influence.groupId != null && (it.mesh.id to it.influenceIndex) !in consumed
		}
		if (remainingGrouped.isNotEmpty()) {
			reconstructGroupedSeamChains(
				remainingGrouped = remainingGrouped,
				byMeshAll = byMeshAll,
				allMeshes = ir.meshes,
				touchedByIndex = touchedByIndex,
				mutatedVertices = mutatedVertices,
				consumed = consumed,
				seams = seams,
				proxyMeshes = proxyMeshes,
				extraBindings = extraBindings,
				existingMeshIds = existingMeshIds,
				fallbackPage = fallbackPage,
			)
		}

		// Precompute vertices that still have unconsumed influences so one-way pairing never targets
		// a mesh vertex that will subsequently be mutated or baked in Step 2.
		val futureMutated = HashMap<String, HashSet<Int>>()
		for (item in allDeformerInfluences) {
			val key = item.mesh.id to item.influenceIndex
			if (key !in consumed) {
				futureMutated.getOrPut(item.mesh.id) { HashSet() }.addAll(touchedByIndex[key].orEmpty())
			}
		}

		// Step 2: Handle remaining influences per mesh via hidden-proxy sequential affine factorization
		// (or exact one-way pairing when partner mesh is unmutated).
		val byMesh = allDeformerInfluences.groupBy { it.mesh.id }
		for (mesh in ir.meshes) {
			val rawRemaining = byMesh[mesh.id].orEmpty().filter { (mesh.id to it.influenceIndex) !in consumed }
			if (rawRemaining.isEmpty()) continue

			// If any remaining influence has 2+ dynamic intensity factors (unreconstructed multi-dynamic
			// cross-term), bake this mesh cleanly via CubismInfluenceBakeFallback.
			if (rawRemaining.any { dynamicFactorCount(it.influence) >= 2 }) {
				fallbackMeshIds.add(mesh.id)
				continue
			}

			val meshGeo = mesh.geometry ?: continue
			val vertexCount = meshGeo.positions.size / 2
			if (vertexCount == 0) continue

			// If any remaining influence overlaps a vertex already mutated by an earlier seam
			// (e.g. a legacy glue), route to clean bake so evaluation order is preserved.
			val alreadyMutated = mutatedVertices[mesh.id]
			if (alreadyMutated != null && rawRemaining.any { item ->
					touchedByIndex[item.mesh.id to item.influenceIndex].orEmpty().any { it in alreadyMutated }
				}
			) {
				fallbackMeshIds.add(mesh.id)
				continue
			}

			// Check if every vertex has at most one dynamic influence (standard case).
			val hasAnyDynamic = rawRemaining.any { isDynamicInfluence(it.influence) }
			if (hasAnyDynamic && rawRemaining.size > 1) {
				val dynamicVerts = HashSet<Int>()
				var overlap = false
				for (item in rawRemaining) {
					if (!isDynamicInfluence(item.influence)) continue
					val sparse = item.influence.vertexIndices.shared()
					val count = if (sparse.isNotEmpty()) sparse.size else vertexCount
					val wArr = item.influence.weights.shared()
					val scale = item.influence.intensity
					for (i in 0 until count) {
						if (i >= wArr.size) break
						if (abs(wArr[i] * scale) < WEIGHT_EPS) continue
						val v = if (sparse.isNotEmpty()) sparse[i] else i
						if (v in 0 until vertexCount && !dynamicVerts.add(v)) {
							overlap = true
							break
						}
					}
					if (overlap) break
				}
				if (overlap) {
					fallbackMeshIds.add(mesh.id)
					continue
				}
			}

			// Single remaining influence: try direct one-way match against an existing mesh whose matched
			// vertices are neither already mutated nor pending mutation in Step 2.
			if (rawRemaining.size == 1 && !hasVertexOverlapWithOther(rawRemaining[0])) {
				val single = rawRemaining[0]
				val direct = tryOneWayPartner(single.mesh, single.influence, ir.meshes, mutatedVertices, futureMutated)
				if (direct != null) {
					seams.add(direct)
					consumed.add(single.mesh.id to single.influenceIndex)
					mutatedVertices.getOrPut(single.mesh.id) { HashSet() }.addAll(touchedByIndex[single.mesh.id to single.influenceIndex].orEmpty())
					continue
				}
			}

			// Order dynamic influences BEFORE static influences so sequential affine factorization
			// produces exact results for all parameter values:
			//   P_1 = P_0 + u_D * I(p) * (P_D - P_0)
			//   P_2 = (1 - u_S) * P_1 + u_S * P_S = (1 - u_S)*P_0 + u_S*P_S + (1 - u_S)*u_D*I(p)*(P_D - P_0)
			val remaining = rawRemaining.sortedBy { if (isDynamicInfluence(it.influence)) 0 else 1 }

			val kCount = remaining.size
			val perInfWeights = Array(kCount) { FloatArray(vertexCount) }
			val perInfRest = Array(kCount) { FloatArray(vertexCount * 2) }
			val perInfActive = Array(kCount) { BooleanArray(vertexCount) }
			val isDynamicStage = BooleanArray(kCount) { isDynamicInfluence(remaining[it].influence) }
			val meshBase = meshGeo.positions.shared()

			for (k in 0 until kCount) {
				val inf = remaining[k].influence
				val sparse = inf.vertexIndices.shared()
				val isSparse = sparse.isNotEmpty()
				val count = if (isSparse) sparse.size else vertexCount
				val wArr = inf.weights.shared()
				val restOverride = inf.sourceRestPositions?.shared()
				val scale = inf.intensity
				for (i in 0 until count) {
					if (i >= wArr.size) break
					val w = wArr[i] * scale
					if (abs(w) < WEIGHT_EPS) continue
					val v = if (isSparse) sparse[i] else i
					if (v !in 0 until vertexCount) continue
					perInfWeights[k][v] = w
					perInfActive[k][v] = true
					val srcIdx = if (restOverride != null) i * 2 else v * 2
					if (restOverride != null && srcIdx + 1 < restOverride.size) {
						perInfRest[k][v * 2] = restOverride[srcIdx]
						perInfRest[k][v * 2 + 1] = restOverride[srcIdx + 1]
					} else {
						perInfRest[k][v * 2] = meshBase[v * 2]
						perInfRest[k][v * 2 + 1] = meshBase[v * 2 + 1]
					}
				}
			}

			// Factor weights backward from stage K-1 (static stages first) down to 0 (dynamic stages).
			val factoredWeights = Array(kCount) { FloatArray(vertexCount) }
			var factorizationValid = true
			for (v in 0 until vertexCount) {
				var staticTailSum = 0f
				for (k in kCount - 1 downTo 0) {
					if (!perInfActive[k][v]) continue
					val alpha = perInfWeights[k][v]
					val denom = 1f - staticTailSum
					val u = if (abs(denom) < 1e-6f) {
						if (abs(alpha) < 1e-6f) 0f else { factorizationValid = false; 0f }
					} else {
						alpha / denom
					}
					if (u < -0.001f || u > 1.001f) {
						factorizationValid = false
					}
					factoredWeights[k][v] = u.coerceIn(0f, 1f)
					if (!isDynamicStage[k]) {
						staticTailSum += alpha
					}
				}
			}

			if (!factorizationValid) {
				fallbackMeshIds.add(mesh.id)
				continue
			}

			for (k in 0 until kCount) {
				val inf = remaining[k].influence
				val src = inf.source as InfluenceSource.DeformerChain
				val activeVerts = (0 until vertexCount).filter { perInfActive[k][it] && abs(factoredWeights[k][it]) >= WEIGHT_EPS }
				if (activeVerts.isEmpty()) continue

				val proxyId = uniqueProxyId(existingMeshIds, mesh.id, k)
				existingMeshIds.add(proxyId)

				val origSparse = inf.vertexIndices.shared()
				val origIndexByVert = HashMap<Int, Int>(activeVerts.size)
				if (origSparse.isNotEmpty()) {
					for (i in origSparse.indices) origIndexByVert[origSparse[i]] = i
				} else {
					for (v in activeVerts) origIndexByVert[v] = v
				}
				val restXs = FloatArray(activeVerts.size) { i -> perInfRest[k][activeVerts[i] * 2] }
				val restYs = FloatArray(activeVerts.size) { i -> perInfRest[k][activeVerts[i] * 2 + 1] }
				val origEntryIndices = IntArray(activeVerts.size) { i -> origIndexByVert[activeVerts[i]] ?: -1 }

				val proxyMesh = buildProxyMesh(
					proxyId = proxyId,
					deformerId = src.deformerId,
					restXs = restXs,
					restYs = restYs,
					sourceInfluence = inf,
					origEntryIndices = origEntryIndices,
					page = if (mesh.page >= 0) mesh.page else fallbackPage,
					tile = mesh.tile,
					textureSource = mesh.textureSource ?: mesh.id,
				)
				proxyMeshes.add(proxyMesh)
				if (proxyMesh.page >= 0) extraBindings[proxyId] = proxyMesh.page

				val pairs = activeVerts.mapIndexed { localIdx, v ->
					CubismSeamPair(vertexA = v, vertexB = localIdx, weightA = factoredWeights[k][v], weightB = 0f)
				}
				val mod = inf.intensityModulators.firstOrNull()
				val track = mod?.track ?: inf.intensityChannels.firstOrNull()
				val baseIntensity = mod?.base ?: 1f
				val seamShapes = mod?.shapes.orEmpty()
				val seamId = inf.id ?: "Seam_${mesh.id}_$k"
				seams.add(
					CubismSeamRecord(
						id = seamId,
						meshA = mesh.id,
						meshB = proxyId,
						pairs = pairs,
						channels = channelsOf(Channel.GLUE_INTENSITY to track),
						intensity = baseIntensity,
						shapes = seamShapes,
					),
				)
				mutatedVertices.getOrPut(mesh.id) { HashSet() }.addAll(activeVerts)
			}
		}

		val supportsBlendShapes = target.supports(RuntimeFeature.MeshWarpBlendShapes)
		// Clear influences on all meshes (baking any fallbackMeshIds via CubismInfluenceBakeFallback,
		// strictly on unconsumed influences so already-emitted seams never double-deform).
		val finalMeshes = ir.meshes.map { mesh ->
			if (mesh.id in fallbackMeshIds) {
				val unconsumed = mesh.influences.filterIndexed { idx, _ -> (mesh.id to idx) !in consumed }
				if (unconsumed.isEmpty()) {
					mesh.copy(influences = emptyList())
				} else {
					CubismInfluenceBakeFallback.bakeSingleMesh(
						ir = ir,
						mesh = mesh.copy(influences = unconsumed),
						supportsBlendShapes = supportsBlendShapes,
					)
				}
			} else if (mesh.influences.isEmpty()) {
				mesh
			} else {
				mesh.copy(influences = emptyList())
			}
		} + proxyMeshes

		val updatedRootChildren = if (proxyMeshes.isEmpty()) {
			ir.rootChildren
		} else {
			ir.rootChildren + proxyMeshes.map { ChildRef.MeshRef(it.id) }
		}
		val updatedTextures = if (extraBindings.isEmpty()) {
			ir.textures
		} else {
			ir.textures.copy(bindings = ir.textures.bindings + extraBindings)
		}

		val loweredIr = ir.copy(
			meshes = finalMeshes,
			rootChildren = updatedRootChildren,
			glues = emptyList(),
			textures = updatedTextures,
		).let { if (proxyMeshes.isEmpty()) it else it.withDerivedRenderRoot() }

		return LoweredInfluences(loweredIr, seams)
	}

	// ---- Exact 1:1 Reciprocal & One-Way Pairing (with Offset/Shape Disambiguation) ----

	private fun tryPairReciprocal(
		groupId: String,
		meshA: Mesh,
		infA: DeformInfluence,
		meshB: Mesh,
		infB: DeformInfluence,
	): CubismSeamRecord? {
		val srcA = infA.source as? InfluenceSource.DeformerChain ?: return null
		val srcB = infB.source as? InfluenceSource.DeformerChain ?: return null
		if (srcA.deformerId != meshB.parent || srcB.deformerId != meshA.parent) return null
		if (infA.intensityChannels != infB.intensityChannels || infA.intensityModulators != infB.intensityModulators) return null

		val matcherA = VertexDeltaMatcher.create(infA, meshB) ?: return null
		val matcherB = VertexDeltaMatcher.create(infB, meshA) ?: return null

		val baseA = meshA.geometry?.positions?.shared() ?: return null
		val baseB = meshB.geometry?.positions?.shared() ?: return null
		val countA = baseA.size / 2
		val countB = baseB.size / 2
		if (countA == 0 || countB == 0) return null

		val mod = infA.intensityModulators.firstOrNull()
		val track = mod?.track ?: infA.intensityChannels.firstOrNull()
		val baseIntensity = mod?.base ?: 1f
		val seamShapes = mod?.shapes.orEmpty()
		val scaleA = infA.intensity
		val scaleB = infB.intensity

		val sparseA = infA.vertexIndices.shared()
		val wA = infA.weights.shared()
		val restA = infA.sourceRestPositions?.shared()
		val nA = if (sparseA.isNotEmpty()) sparseA.size else countA
		val sparseB = infB.vertexIndices.shared()
		val wB = infB.weights.shared()
		val restB = infB.sourceRestPositions?.shared()
		val nB = if (sparseB.isNotEmpty()) sparseB.size else countB

		val infBEntryByVert = HashMap<Int, Int>(nB)
		val infBVerts = HashSet<Int>(nB)
		for (i in 0 until nB) {
			if (i >= wB.size) break
			if (abs(wB[i] * scaleB) >= WEIGHT_EPS) {
				val vB = if (sparseB.isNotEmpty()) sparseB[i] else i
				infBVerts.add(vB)
				infBEntryByVert[vB] = i
			}
		}
		val pairMap = LinkedHashMap<Pair<Int, Int>, Pair<Float, Float>>()
		val pairedBByA = HashMap<Int, Int>()
		val pairedAByB = HashMap<Int, Int>()

		for (i in 0 until nA) {
			if (i >= wA.size) break
			val vA = if (sparseA.isNotEmpty()) sparseA[i] else i
			val weight = wA[i] * scaleA
			if (abs(weight) < WEIGHT_EPS) continue
			val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
			val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]

			// When matching vA against candidate vB in meshB:
			// 1. Always check rest position + matcherA (infA.localOffsets/localShapes vs meshB at vB).
			// 2. When vB is in infB, prefer vB whose reciprocal infB entry ALSO matches vA on meshA!
			val reciprocalCheck: (Int) -> Float = { candB ->
				val jB = infBEntryByVert[candB]
				if (jB == null) {
					0f
				} else {
					val rbx = if (restB != null && jB * 2 + 1 < restB.size) restB[jB * 2] else baseB[candB * 2]
					val rby = if (restB != null && jB * 2 + 1 < restB.size) restB[jB * 2 + 1] else baseB[candB * 2 + 1]
					if (!isWithinEps(baseA, vA, rbx, rby)) Float.NaN else matcherB.deltaErrorSq(jB, vA)
				}
			}

			val vB = findBestMatchingVertex(
				positions = baseB,
				x = rx,
				y = ry,
				entryIndex = i,
				matcher = matcherA,
				preferred = infBVerts,
				excluded = pairedAByB.keys,
				extraCost = reciprocalCheck,
			)?.vertex
				?: findBestMatchingVertex(
					positions = baseB,
					x = rx,
					y = ry,
					entryIndex = i,
					matcher = matcherA,
					excluded = pairedAByB.keys,
				)?.vertex
				?: findBestMatchingVertex(
					positions = baseB,
					x = rx,
					y = ry,
					entryIndex = i,
					matcher = matcherA,
				)?.vertex
				?: return null

			pairMap[vA to vB] = weight to 0f
			pairedBByA[vA] = vB
			pairedAByB[vB] = vA
		}

		// Map each vertex in infB to its matched vertex in meshA, verifying both rest position and
		// offset/shape deltas via matcherB.
		for (i in 0 until nB) {
			if (i >= wB.size) break
			val vB = if (sparseB.isNotEmpty()) sparseB[i] else i
			val weight = wB[i] * scaleB
			if (abs(weight) < WEIGHT_EPS) continue
			val rx = if (restB != null && i * 2 + 1 < restB.size) restB[i * 2] else baseB[vB * 2]
			val ry = if (restB != null && i * 2 + 1 < restB.size) restB[i * 2 + 1] else baseB[vB * 2 + 1]
			val existingA = pairedAByB[vB]
			val vA = if (
				existingA != null &&
				isWithinEps(baseA, existingA, rx, ry) &&
				!matcherB.deltaErrorSq(i, existingA).isNaN()
			) {
				existingA
			} else {
				findBestMatchingVertex(
					positions = baseA,
					x = rx,
					y = ry,
					entryIndex = i,
					matcher = matcherB,
					excluded = pairedBByA.keys,
				)?.vertex
					?: findBestMatchingVertex(
						positions = baseA,
						x = rx,
						y = ry,
						entryIndex = i,
						matcher = matcherB,
					)?.vertex
					?: return null
			}
			val prev = pairMap[vA to vB]
			pairMap[vA to vB] = (prev?.first ?: 0f) to weight
		}

		if (pairMap.isEmpty()) return null
		val pairs = pairMap.entries.map { (ab, ww) ->
			CubismSeamPair(ab.first, ab.second, ww.first, ww.second)
		}
		return CubismSeamRecord(
			id = groupId,
			meshA = meshA.id,
			meshB = meshB.id,
			pairs = pairs,
			channels = channelsOf(Channel.GLUE_INTENSITY to track),
			intensity = baseIntensity,
			shapes = seamShapes,
		)
	}

	private fun tryOneWayPartner(
		meshA: Mesh,
		infA: DeformInfluence,
		allMeshes: List<Mesh>,
		mutatedVertices: Map<String, Set<Int>>,
		futureMutated: Map<String, Set<Int>>,
	): CubismSeamRecord? {
		val srcA = infA.source as? InfluenceSource.DeformerChain ?: return null
		val baseA = meshA.geometry?.positions?.shared() ?: return null
		val countA = baseA.size / 2
		val sparseA = infA.vertexIndices.shared()
		val wA = infA.weights.shared()
		val restA = infA.sourceRestPositions?.shared()
		val nA = if (sparseA.isNotEmpty()) sparseA.size else countA
		val mod = infA.intensityModulators.firstOrNull()
		val track = mod?.track ?: infA.intensityChannels.firstOrNull()
		val baseIntensity = mod?.base ?: 1f
		val seamShapes = mod?.shapes.orEmpty()
		val scaleA = infA.intensity
		var best: CubismSeamRecord? = null
		var bestScore = Float.MAX_VALUE

		for (candidate in allMeshes) {
			if (candidate.id == meshA.id) continue
			if (candidate.parent != srcA.deformerId) continue
			val candidateMutated = mutatedVertices[candidate.id].orEmpty()
			val candidateFuture = futureMutated[candidate.id].orEmpty()
			val matcher = VertexDeltaMatcher.create(infA, candidate) ?: continue
			val baseB = candidate.geometry?.positions?.shared() ?: continue
			val pairs = ArrayList<CubismSeamPair>(nA)
			var score = 0f
			var allMatched = true
			for (i in 0 until nA) {
				if (i >= wA.size) break
				val vA = if (sparseA.isNotEmpty()) sparseA[i] else i
				val weight = wA[i] * scaleA
				if (abs(weight) < WEIGHT_EPS) continue
				val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
				val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]
				val match = findBestMatchingVertex(baseB, rx, ry, entryIndex = i, matcher = matcher)
				val vB = match?.vertex
				if (vB == null || vB in candidateMutated || vB in candidateFuture) {
					allMatched = false
					break
				}
				pairs.add(CubismSeamPair(vA, vB, weight, 0f))
				score += match.score
			}
			if (allMatched && pairs.isNotEmpty() && score < bestScore) {
				bestScore = score
				best = CubismSeamRecord(
					id = infA.groupId ?: infA.id,
					meshA = meshA.id,
					meshB = candidate.id,
					pairs = pairs,
					channels = channelsOf(Channel.GLUE_INTENSITY to track),
					intensity = baseIntensity,
					shapes = seamShapes,
				)
				if (score == 0f) return best
			}
		}
		return best
	}

	private fun touchedVertices(mesh: Mesh, inf: DeformInfluence): Set<Int> {
		val count = (mesh.geometry?.positions?.size ?: 0) / 2
		if (count == 0) return emptySet()
		val sparse = inf.vertexIndices.shared()
		val isSparse = sparse.isNotEmpty()
		val n = if (isSparse) sparse.size else count
		val wArr = inf.weights.shared()
		val scale = inf.intensity
		val out = HashSet<Int>(n)
		for (i in 0 until n) {
			if (i >= wArr.size) break
			if (abs(wArr[i] * scale) < WEIGHT_EPS) continue
			val v = if (isSparse) sparse[i] else i
			if (v in 0 until count) out.add(v)
		}
		return out
	}
}
