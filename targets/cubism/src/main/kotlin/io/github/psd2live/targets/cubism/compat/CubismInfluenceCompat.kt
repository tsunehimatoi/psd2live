package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.ChannelValue
import io.github.psd2live.format.model.ChildRef
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.Floats
import io.github.psd2live.format.model.InfluenceBlendMode
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Ints
import io.github.psd2live.format.model.KeyGrid
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.format.model.MeshGeometry
import io.github.psd2live.format.model.RigIR
import io.github.psd2live.targets.cubism.ExportNotice
import io.github.psd2live.targets.cubism.RuntimeTarget
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.internal.withDerivedRenderRoot
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceBakeFallback
import io.github.psd2live.targets.cubism.lowering.CubismInfluenceStrategy
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import io.github.psd2live.targets.cubism.lowering.LoweredInfluences
import kotlin.math.abs

/**
 * Isolated, cleanly removable compatibility translator for `:targets:cubism`.
 *
 * Translates per-mesh independent [DeformInfluence] (`INFL`, `WEIGHTED_SUM`) bindings back into
 * Cubism-private [CubismSeamRecord]s for 99.9%+ round-trip fidelity (AC-1):
 * 1. Exact 1:1 reciprocal pairing of 2-mesh seams (zero proxy meshes) when two meshes share a
 *    `groupId` and matching rest/deformer/intensity metadata.
 * 2. Exact one-way pairing when a single mesh's influence matches an unmutated partner mesh.
 * 3. Exact hidden-proxy (`opacity = 0f`) sequential affine factorization for arbitrary multi-source,
 *    user-authored, or chained static-intensity `INFL` bindings.
 * 4. Automatic per-mesh fallback to [CubismInfluenceBakeFallback] for rare multi-dynamic-intensity
 *    cross-terms (`intensityChannels.size >= 2`).
 *
 * Deleting this file leaves the entire project compiling cleanly and falling back to
 * [CubismInfluenceBakeFallback] (AC-3).
 */
internal class CubismInfluenceCompat : CubismInfluenceStrategy {
	private companion object {
		const val POS_MATCH_EPS = 1e-3f
		const val WEIGHT_EPS = 1e-7f
	}

	private data class IndexedInfluence(
		val mesh: Mesh,
		val influenceIndex: Int,
		val influence: DeformInfluence,
	)

	override fun lower(ir: RigIR, target: RuntimeTarget, notices: MutableList<ExportNotice>): LoweredInfluences {
		val seams = ArrayList<CubismSeamRecord>()
		val consumed = HashSet<Pair<String, Int>>() // (meshId, influenceIndex)
		val mutatedMeshes = HashSet<String>() // meshes whose vertices are already modified by an emitted seam
		val proxyMeshes = ArrayList<Mesh>()
		val extraBindings = HashMap<String, Int>()
		val fallbackMeshIds = HashSet<String>()

		// Carry any legacy glues through first if a caller passed them.
		for (legacy in ir.glues) {
			seams.add(CubismSeamRecord.fromLegacyGlue(legacy))
			mutatedMeshes.add(legacy.meshA)
			mutatedMeshes.add(legacy.meshB)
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

		// Step 1: Group by non-null groupId in evaluation order to reconstruct exact 1:1 reciprocal seams
		// (only when neither mesh participates in additional multi-source/chained influences).
		val byGroup = allDeformerInfluences
			.filter { it.influence.groupId != null }
			.groupBy { it.influence.groupId!! }
			.entries
			.sortedBy { (_, list) -> list.minOf { it.influence.order } }

		for ((groupId, members) in byGroup) {
			val distinctMeshes = members.map { it.mesh.id }.distinct()
			if (distinctMeshes.size == 2 && members.size == 2) {
				val a = members[0]
				val b = members[1]
				if (byMeshAll[a.mesh.id].orEmpty().size != 1 || byMeshAll[b.mesh.id].orEmpty().size != 1) continue
				val pairKeyA = a.mesh.id to a.influenceIndex
				val pairKeyB = b.mesh.id to b.influenceIndex
				if (pairKeyA in consumed || pairKeyB in consumed) continue
				if (a.mesh.id in mutatedMeshes || b.mesh.id in mutatedMeshes) continue
				if (a.influence.intensityChannels.size > 1 || b.influence.intensityChannels.size > 1) continue
				val seam = tryPairReciprocal(groupId, a.mesh, a.influence, b.mesh, b.influence)
				if (seam != null) {
					seams.add(seam)
					consumed.add(pairKeyA)
					consumed.add(pairKeyB)
					mutatedMeshes.add(a.mesh.id)
					mutatedMeshes.add(b.mesh.id)
				}
			}
		}

		// Step 2: Handle remaining influences per mesh via hidden-proxy sequential affine factorization
		// (or exact one-way pairing when partner mesh is unmutated).
		val existingMeshIds = ir.meshes.mapTo(HashSet()) { it.id }
		val fallbackPage = ir.meshes.firstOrNull { it.page >= 0 }?.page
			?: ir.textures.bindings.values.firstOrNull()
			?: 0

		val byMesh = allDeformerInfluences.groupBy { it.mesh.id }
		for (mesh in ir.meshes) {
			val remaining = byMesh[mesh.id].orEmpty().filter { (mesh.id to it.influenceIndex) !in consumed }
			if (remaining.isEmpty()) continue

			// If any remaining influence has 2+ dynamic intensity channels (multi-dynamic chain cross-term),
			// bake this mesh cleanly via CubismInfluenceBakeFallback.
			if (remaining.any { it.influence.intensityChannels.size >= 2 }) {
				fallbackMeshIds.add(mesh.id)
				continue
			}

			val meshGeo = mesh.geometry ?: continue
			val vertexCount = meshGeo.positions.size / 2
			if (vertexCount == 0) continue

			// Check if every vertex has at most one dynamic influence (standard case).
			val hasAnyDynamic = remaining.any { it.influence.intensityChannels.isNotEmpty() }
			if (hasAnyDynamic && remaining.size > 1) {
				// Check if dynamic influences overlap on any vertex.
				val dynamicVerts = HashSet<Int>()
				var overlap = false
				for (item in remaining) {
					val sparse = item.influence.vertexIndices.shared()
					val count = if (sparse.isNotEmpty()) sparse.size else vertexCount
					for (i in 0 until count) {
						val v = if (sparse.isNotEmpty()) sparse[i] else i
						if (item.influence.intensityChannels.isNotEmpty() && !dynamicVerts.add(v)) {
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

			// Single remaining influence: try direct one-way match against an existing unmutated mesh first.
			if (remaining.size == 1 && mesh.id !in mutatedMeshes) {
				val single = remaining[0]
				val direct = tryOneWayPartner(single.mesh, single.influence, ir.meshes, mutatedMeshes)
				if (direct != null) {
					seams.add(direct)
					consumed.add(single.mesh.id to single.influenceIndex)
					mutatedMeshes.add(single.mesh.id)
					continue
				}
			}

			// Exact K-stage hidden-proxy affine factorization:
			// For vertex v with static weights a_1..a_K: u_K = a_K, u_k = a_k / (1 - sum_{j=k+1..K} a_j).
			val kCount = remaining.size
			val perInfWeights = Array(kCount) { FloatArray(vertexCount) }
			val perInfRest = Array(kCount) { FloatArray(vertexCount * 2) }
			val perInfActive = Array(kCount) { BooleanArray(vertexCount) }
			val meshBase = meshGeo.positions.shared()

			for (k in 0 until kCount) {
				val inf = remaining[k].influence
				val sparse = inf.vertexIndices.shared()
				val isSparse = sparse.isNotEmpty()
				val count = if (isSparse) sparse.size else vertexCount
				val wArr = inf.weights.shared()
				val restOverride = inf.sourceRestPositions?.shared()
				val staticScale = if (inf.intensityChannels.isEmpty()) inf.intensity else 1f
				for (i in 0 until count) {
					if (i >= wArr.size) break
					val w = wArr[i] * staticScale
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

			// Factor weights backward from stage K-1 down to 0.
			val factoredWeights = Array(kCount) { FloatArray(vertexCount) }
			var factorizationValid = true
			for (v in 0 until vertexCount) {
				var tailSum = 0f
				for (k in kCount - 1 downTo 0) {
					if (!perInfActive[k][v]) continue
					val alpha = perInfWeights[k][v]
					val denom = 1f - tailSum
					val u = if (abs(denom) < 1e-6f) {
						if (abs(alpha) < 1e-6f) 0f else { factorizationValid = false; 0f }
					} else {
						alpha / denom
					}
					if (u < -0.001f || u > 1.001f) {
						factorizationValid = false
					}
					factoredWeights[k][v] = u.coerceIn(0f, 1f)
					tailSum += alpha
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

				// Build minimal proxy geometry: at least 3 vertices so Cubism accepts a valid ArtMesh.
				val proxyVertCount = maxOf(activeVerts.size, 3)
				val proxyPos = FloatArray(proxyVertCount * 2)
				val proxyUvs = FloatArray(proxyVertCount * 2)
				for (i in activeVerts.indices) {
					val v = activeVerts[i]
					proxyPos[i * 2] = perInfRest[k][v * 2]
					proxyPos[i * 2 + 1] = perInfRest[k][v * 2 + 1]
				}
				for (i in activeVerts.size until proxyVertCount) {
					proxyPos[i * 2] = proxyPos[0]
					proxyPos[i * 2 + 1] = proxyPos[1]
				}
				val proxyIndices = intArrayOf(0, 1, 2)

				// Remap localOffsets / localShapes if present to match activeVerts -> 0 until proxyVertCount.
				val origSparse = inf.vertexIndices.shared()
				val origIndexByVert = HashMap<Int, Int>(activeVerts.size)
				if (origSparse.isNotEmpty()) {
					for (i in origSparse.indices) origIndexByVert[origSparse[i]] = i
				} else {
					for (v in activeVerts) origIndexByVert[v] = v
				}
				val proxyOffsets = inf.localOffsets?.let { grid ->
					KeyGrid(
						grid.axes,
						grid.cells.map { cell ->
							val srcD = cell.form.deltas.shared()
							val outD = FloatArray(proxyVertCount * 2)
							for (i in activeVerts.indices) {
								val oi = origIndexByVert[activeVerts[i]] ?: continue
								if (oi * 2 + 1 < srcD.size) {
									outD[i * 2] = srcD[oi * 2]
									outD[i * 2 + 1] = srcD[oi * 2 + 1]
								}
							}
							cell.copy(form = cell.form.copy(deltas = Floats.wrap(outD)))
						},
					)
				}
				val proxyShapes = inf.localShapes.map { binding ->
					binding.copy(
						shapes = binding.shapes.map { shape ->
							shape?.let { s ->
								val srcD = s.deltas.shared()
								val outD = FloatArray(proxyVertCount * 2)
								for (i in activeVerts.indices) {
									val oi = origIndexByVert[activeVerts[i]] ?: continue
									if (oi * 2 + 1 < srcD.size) {
										outD[i * 2] = srcD[oi * 2]
										outD[i * 2 + 1] = srcD[oi * 2 + 1]
									}
								}
								s.copy(deltas = Floats.wrap(outD))
							}
						},
					)
				}

				val proxyMesh = Mesh(
					id = proxyId,
					name = proxyId,
					parent = src.deformerId,
					geometry = MeshGeometry(Floats.wrap(proxyPos), Floats.wrap(proxyUvs), Ints.wrap(proxyIndices)),
					offsets = proxyOffsets ?: if (src.deformerId != null) KeyGrid.single(io.github.psd2live.format.model.MeshOffsets(Floats.wrap(FloatArray(proxyVertCount * 2)))) else null,
					shapes = proxyShapes,
					opacity = 0f,
					drawOrder = 0f,
					culling = false,
					visible = true,
					selectable = false,
					page = if (mesh.page >= 0) mesh.page else fallbackPage,
					tile = mesh.tile,
				)
				proxyMeshes.add(proxyMesh)
				if (proxyMesh.page >= 0) extraBindings[proxyId] = proxyMesh.page

				val pairs = activeVerts.mapIndexed { localIdx, v ->
					CubismSeamPair(vertexA = v, vertexB = localIdx, weightA = factoredWeights[k][v], weightB = 0f)
				}
				val track = inf.intensityChannels.firstOrNull()
				val seamId = inf.id ?: "Seam_${mesh.id}_$k"
				seams.add(
					CubismSeamRecord(
						id = seamId,
						meshA = mesh.id,
						meshB = proxyId,
						pairs = pairs,
						channels = channelsOf(Channel.GLUE_INTENSITY to track),
						intensity = if (track != null) 1f else 1f,
					),
				)
				mutatedMeshes.add(mesh.id)
			}
		}

		// Clear influences on all meshes (baking any fallbackMeshIds via CubismInfluenceBakeFallback).
		val finalMeshes = ir.meshes.map { mesh ->
			if (mesh.id in fallbackMeshIds) {
				CubismInfluenceBakeFallback.bakeSingleMesh(ir, mesh)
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
		if (infA.intensityChannels != infB.intensityChannels) return null

		val baseA = meshA.geometry?.positions?.shared() ?: return null
		val baseB = meshB.geometry?.positions?.shared() ?: return null
		val countA = baseA.size / 2
		val countB = baseB.size / 2
		if (countA == 0 || countB == 0) return null

		val track = infA.intensityChannels.firstOrNull()
		val scaleA = if (track == null) infA.intensity else 1f
		val scaleB = if (track == null) infB.intensity else 1f

		// Map each vertex in infA to its matched vertex in meshB.
		val sparseA = infA.vertexIndices.shared()
		val wA = infA.weights.shared()
		val restA = infA.sourceRestPositions?.shared()
		val nA = if (sparseA.isNotEmpty()) sparseA.size else countA
		val pairMap = LinkedHashMap<Pair<Int, Int>, Pair<Float, Float>>()

		for (i in 0 until nA) {
			if (i >= wA.size) break
			val vA = if (sparseA.isNotEmpty()) sparseA[i] else i
			val weight = wA[i] * scaleA
			if (abs(weight) < WEIGHT_EPS) continue
			val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
			val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]
			val vB = findMatchingVertex(baseB, rx, ry) ?: return null
			pairMap[vA to vB] = weight to 0f
		}

		// Map each vertex in infB to its matched vertex in meshA.
		val sparseB = infB.vertexIndices.shared()
		val wB = infB.weights.shared()
		val restB = infB.sourceRestPositions?.shared()
		val nB = if (sparseB.isNotEmpty()) sparseB.size else countB
		for (i in 0 until nB) {
			if (i >= wB.size) break
			val vB = if (sparseB.isNotEmpty()) sparseB[i] else i
			val weight = wB[i] * scaleB
			if (abs(weight) < WEIGHT_EPS) continue
			val rx = if (restB != null && i * 2 + 1 < restB.size) restB[i * 2] else baseB[vB * 2]
			val ry = if (restB != null && i * 2 + 1 < restB.size) restB[i * 2 + 1] else baseB[vB * 2 + 1]
			val vA = findMatchingVertex(baseA, rx, ry) ?: return null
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
			intensity = 1f,
		)
	}

	private fun tryOneWayPartner(
		meshA: Mesh,
		infA: DeformInfluence,
		allMeshes: List<Mesh>,
		mutatedMeshes: Set<String>,
	): CubismSeamRecord? {
		val srcA = infA.source as? InfluenceSource.DeformerChain ?: return null
		val baseA = meshA.geometry?.positions?.shared() ?: return null
		val countA = baseA.size / 2
		val sparseA = infA.vertexIndices.shared()
		val wA = infA.weights.shared()
		val restA = infA.sourceRestPositions?.shared()
		val nA = if (sparseA.isNotEmpty()) sparseA.size else countA
		val track = infA.intensityChannels.firstOrNull()
		val scaleA = if (track == null) infA.intensity else 1f

		for (candidate in allMeshes) {
			if (candidate.id == meshA.id || candidate.id in mutatedMeshes) continue
			if (candidate.parent != srcA.deformerId) continue
			// Only pair directly if localOffsets/localShapes compatibility is trivial (both absent).
			if ((infA.localOffsets != null) != (candidate.offsets != null)) continue
			if (infA.localOffsets != null) continue
			if (infA.localShapes.isNotEmpty() || candidate.shapes.isNotEmpty()) continue
			val baseB = candidate.geometry?.positions?.shared() ?: continue
			val pairs = ArrayList<CubismSeamPair>(nA)
			var allMatched = true
			for (i in 0 until nA) {
				if (i >= wA.size) break
				val vA = if (sparseA.isNotEmpty()) sparseA[i] else i
				val weight = wA[i] * scaleA
				if (abs(weight) < WEIGHT_EPS) continue
				val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
				val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]
				val vB = findMatchingVertex(baseB, rx, ry)
				if (vB == null) { allMatched = false; break }
				pairs.add(CubismSeamPair(vA, vB, weight, 0f))
			}
			if (allMatched && pairs.isNotEmpty()) {
				return CubismSeamRecord(
					id = infA.groupId ?: infA.id,
					meshA = meshA.id,
					meshB = candidate.id,
					pairs = pairs,
					channels = channelsOf(Channel.GLUE_INTENSITY to track),
					intensity = 1f,
				)
			}
		}
		return null
	}

	private fun findMatchingVertex(positions: FloatArray, x: Float, y: Float): Int? {
		val count = positions.size / 2
		var bestIdx = -1
		var bestDistSq = POS_MATCH_EPS * POS_MATCH_EPS
		for (v in 0 until count) {
			val dx = positions[v * 2] - x
			val dy = positions[v * 2 + 1] - y
			val d2 = dx * dx + dy * dy
			if (d2 <= bestDistSq) {
				bestDistSq = d2
				bestIdx = v
				if (d2 == 0f) return v
			}
		}
		return if (bestIdx >= 0) bestIdx else null
	}

	private fun uniqueProxyId(existing: Set<String>, meshId: String, index: Int): String {
		var candidate = "__p2l_proxy_${meshId}_$index"
		var suffix = 2
		while (candidate in existing) {
			candidate = "__p2l_proxy_${meshId}_${index}_$suffix"
			suffix++
		}
		return candidate
	}
}
