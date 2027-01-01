/** Compatibility lowering that translates DeformInfluence bindings into Cubism seam records. */
package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.BlendBinding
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
import io.github.psd2live.format.model.MeshOffsets
import io.github.psd2live.format.model.MeshShape
import io.github.psd2live.format.model.Rgb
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
import kotlin.math.roundToInt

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
 * Deleting this file leaves the entire project compiling cleanly and falling back to
 * [CubismInfluenceBakeFallback] (AC-3).
 */
internal class CubismInfluenceCompat : CubismInfluenceStrategy {
	private companion object {
		const val POS_MATCH_EPS = 1e-3f
		const val OFFSET_MATCH_EPS = 1e-3f
		const val WEIGHT_EPS = 1e-7f
		const val SOLVE_TOL = 1e-3f
	}

	private data class DynamicIntensity(
		val track: KeyGrid<ChannelValue>?,
		val base: Float,
		val shapes: List<BlendBinding<Float>>,
	)

	private fun dynamicFactorCount(inf: DeformInfluence): Int =
		inf.intensityChannels.size + inf.intensityModulators.size

	private fun isDynamicInfluence(inf: DeformInfluence): Boolean =
		inf.intensityChannels.isNotEmpty() || inf.intensityModulators.isNotEmpty()

	private data class IndexedInfluence(
		val mesh: Mesh,
		val influenceIndex: Int,
		val influence: DeformInfluence,
	)

	private data class SeamKey(
		val order: Int,
		val groupId: String,
	) : Comparable<SeamKey> {
		override fun compareTo(other: SeamKey): Int {
			val cmp = order.compareTo(other.order)
			return if (cmp != 0) cmp else groupId.compareTo(other.groupId)
		}
	}

	private sealed interface OriginRef {
		data class MeshVertex(val meshId: String, val vertex: Int) : OriginRef
		data class External(val groupKey: String, val vertex: Int) : OriginRef
	}

	private data class SymTerm(
		val origin: OriginRef,
		val channels: List<Int>,
	)

	private data class ExternalVertexSpec(
		val deformerId: String?,
		val restX: Float,
		val restY: Float,
		val sourceInfluence: DeformInfluence,
		val sourceEntryIndex: Int,
		val referencePage: Int,
		val referenceTile: String?,
		val referenceMeshId: String? = null,
	)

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

	private fun buildProxyMesh(
		proxyId: String,
		deformerId: String?,
		restXs: FloatArray,
		restYs: FloatArray,
		sourceInfluence: DeformInfluence,
		origEntryIndices: IntArray,
		page: Int,
		tile: String?,
		textureSource: String? = null,
	): Mesh {
		val activeCount = restXs.size
		val proxyVertCount = maxOf(activeCount, 3)
		val proxyPos = FloatArray(proxyVertCount * 2)
		val proxyUvs = FloatArray(proxyVertCount * 2)
		for (i in 0 until activeCount) {
			proxyPos[i * 2] = restXs[i]
			proxyPos[i * 2 + 1] = restYs[i]
		}
		for (i in activeCount until proxyVertCount) {
			proxyPos[i * 2] = proxyPos[0]
			proxyPos[i * 2 + 1] = proxyPos[1]
		}
		val proxyIndices = intArrayOf(0, 1, 2)

		val proxyOffsets = sourceInfluence.localOffsets?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.map { cell ->
					val srcD = cell.form.deltas.shared()
					val outD = FloatArray(proxyVertCount * 2)
					for (i in 0 until activeCount) {
						val oi = origEntryIndices[i]
						if (oi >= 0 && oi * 2 + 1 < srcD.size) {
							outD[i * 2] = srcD[oi * 2]
							outD[i * 2 + 1] = srcD[oi * 2 + 1]
						}
					}
					cell.copy(form = cell.form.copy(deltas = Floats.wrap(outD)))
				},
			)
		}
		// Zero drawOrder/opacity/color on proxy BlendShapes so hidden proxy meshes never leak
		// non-zero opacity or drawOrder when a BlendShape parameter is non-neutral.
		val proxyShapes = sourceInfluence.localShapes.map { binding ->
			binding.copy(
				shapes = binding.shapes.map { shape ->
					shape?.let { s ->
						val srcD = s.deltas.shared()
						val outD = FloatArray(proxyVertCount * 2)
						for (i in 0 until activeCount) {
							val oi = origEntryIndices[i]
							if (oi >= 0 && oi * 2 + 1 < srcD.size) {
								outD[i * 2] = srcD[oi * 2]
								outD[i * 2 + 1] = srcD[oi * 2 + 1]
							}
						}
						s.copy(
							deltas = Floats.wrap(outD),
							drawOrder = 0f,
							opacity = 0f,
							multiply = Rgb.White,
							screen = Rgb.Black,
						)
					}
				},
			)
		}

		return Mesh(
			id = proxyId,
			name = proxyId,
			parent = deformerId,
			geometry = MeshGeometry(Floats.wrap(proxyPos), Floats.wrap(proxyUvs), Ints.wrap(proxyIndices)),
			offsets = proxyOffsets ?: if (deformerId != null) KeyGrid.single(MeshOffsets(Floats.wrap(FloatArray(proxyVertCount * 2)))) else null,
			shapes = proxyShapes,
			opacity = 0f,
			drawOrder = 0f,
			culling = false,
			visible = true,
			selectable = false,
			page = page,
			tile = tile,
			textureSource = textureSource,
		)
	}

	// ---- Exact Chained & Multi-Dynamic Seam Reconstruction (Step 1.5) ----

	private fun reconstructGroupedSeamChains(
		remainingGrouped: List<IndexedInfluence>,
		byMeshAll: Map<String, List<IndexedInfluence>>,
		allMeshes: List<Mesh>,
		touchedByIndex: Map<Pair<String, Int>, Set<Int>>,
		mutatedVertices: MutableMap<String, HashSet<Int>>,
		consumed: MutableSet<Pair<String, Int>>,
		seams: MutableList<CubismSeamRecord>,
		proxyMeshes: MutableList<Mesh>,
		extraBindings: MutableMap<String, Int>,
		existingMeshIds: MutableSet<String>,
		fallbackPage: Int,
	) {
		val meshById = allMeshes.associateBy { it.id }

		// Partition remainingGrouped into connected components by shared mesh or shared SeamKey.
		val uf = HashMap<String, String>()
		fun find(x: String): String {
			var cur = x
			while (uf[cur] != null && uf[cur] != cur) cur = uf[cur]!!
			var p = x
			while (uf[p] != null && uf[p] != cur) {
				val next = uf[p]!!
				uf[p] = cur
				p = next
			}
			return cur
		}
		fun union(a: String, b: String) {
			val ra = find(a)
			val rb = find(b)
			if (ra != rb) uf[ra] = rb
		}
		val byKeyAll = remainingGrouped.groupBy { SeamKey(it.influence.order, it.influence.groupId!!) }
		for (item in remainingGrouped) uf.putIfAbsent(item.mesh.id, item.mesh.id)
		for ((_, members) in byKeyAll) {
			val first = members[0].mesh.id
			for (i in 1 until members.size) union(first, members[i].mesh.id)
		}

		val components = remainingGrouped.groupBy { find(it.mesh.id) }.values
		for (comp in components) {
			// Skip if any vertex in this component is already mutated by an earlier seam
			// or overlaps an out-of-component (e.g. ungrouped) influence on the same mesh.
			val compKeys = comp.mapTo(HashSet()) { it.mesh.id to it.influenceIndex }
			val hasExternalOverlap = comp.any { item ->
				val mine = touchedByIndex[item.mesh.id to item.influenceIndex].orEmpty()
				if (mine.isEmpty()) return@any false
				val already = mutatedVertices[item.mesh.id]
				if (already != null && mine.any { it in already }) return@any true
				byMeshAll[item.mesh.id].orEmpty().any { other ->
					(other.mesh.id to other.influenceIndex) !in compKeys &&
						mine.any { it in touchedByIndex[other.mesh.id to other.influenceIndex].orEmpty() }
				}
			}
			if (hasExternalOverlap) continue

			val reconstructed = tryReconstructComponent(
				comp = comp,
				allMeshes = allMeshes,
				meshById = meshById,
				mutatedVertices = mutatedVertices,
				existingMeshIds = existingMeshIds,
				fallbackPage = fallbackPage,
			) ?: continue

			seams.addAll(reconstructed.seams)
			for (proxy in reconstructed.proxies) {
				proxyMeshes.add(proxy)
				existingMeshIds.add(proxy.id)
				if (proxy.page >= 0) extraBindings[proxy.id] = proxy.page
			}
			for (item in comp) {
				consumed.add(item.mesh.id to item.influenceIndex)
				mutatedVertices.getOrPut(item.mesh.id) { HashSet() }
					.addAll(touchedByIndex[item.mesh.id to item.influenceIndex].orEmpty())
			}
		}
	}

	private data class ReconstructedComponent(
		val seams: List<CubismSeamRecord>,
		val proxies: List<Mesh>,
	)

	private data class ResolvedEntry(
		val targetVertex: Int,
		val weight: Float,
		val origin: OriginRef,
		val channelIds: List<Int>,
		val seamKey: SeamKey,
	)

	private fun tryReconstructComponent(
		comp: List<IndexedInfluence>,
		allMeshes: List<Mesh>,
		meshById: Map<String, Mesh>,
		mutatedVertices: Map<String, Set<Int>>,
		existingMeshIds: Set<String>,
		fallbackPage: Int,
	): ReconstructedComponent? {
		// Canonicalize dynamic intensity factors (pure grids or blended modulators) within this component.
		val channelList = ArrayList<DynamicIntensity>()
		val channelIdMap = HashMap<DynamicIntensity, Int>()
		fun channelIdOf(factor: DynamicIntensity): Int =
			channelIdMap.getOrPut(factor) {
				channelList.add(factor)
				channelList.lastIndex
			}

		val compMeshIds = comp.mapTo(HashSet()) { it.mesh.id }
		val meshesBySeamKey = comp.groupBy({ SeamKey(it.influence.order, it.influence.groupId!!) }, { it.mesh.id })
			.mapValues { it.value.toHashSet() }

		// Track external origins (for omitted/hidden partners in a chain).
		val externalGroupSpecs = LinkedHashMap<String, ArrayList<ExternalVertexSpec>>()
		val externalKeyToRef = HashMap<String, OriginRef.External>()

		fun internExternal(
			seamKey: SeamKey,
			deformerId: String?,
			rx: Float,
			ry: Float,
			inf: DeformInfluence,
			entryIdx: Int,
			refMesh: Mesh,
		): OriginRef.External {
			val qx = (rx * 10000f).roundToInt()
			val qy = (ry * 10000f).roundToInt()
			val groupKey = "${seamKey.order}:${seamKey.groupId}:${deformerId.orEmpty()}"
			val sig = "$groupKey:$qx:$qy:${entryDeltaSignature(inf, entryIdx)}"
			return externalKeyToRef.getOrPut(sig) {
				val list = externalGroupSpecs.getOrPut(groupKey) { ArrayList() }
				val idx = list.size
				list.add(
					ExternalVertexSpec(
						deformerId = deformerId,
						restX = rx,
						restY = ry,
						sourceInfluence = inf,
						sourceEntryIndex = entryIdx,
						referencePage = if (refMesh.page >= 0) refMesh.page else fallbackPage,
						referenceTile = refMesh.tile,
						referenceMeshId = refMesh.textureSource ?: refMesh.id,
					),
				)
				OriginRef.External(groupKey, idx)
			}
		}

		// Resolve every influence in the component to concrete (targetVertex, weight, OriginRef, channelIds).
		val resolvedByMesh = HashMap<String, ArrayList<ResolvedEntry>>()
		val resolvedByKey = HashMap<SeamKey, ArrayList<Pair<String, ResolvedEntry>>>()

		// Track already-chosen origin meshes for (meshId, seamKey, channelIds) so distinct influences
		// on the same mesh with identical (seamKey, channelIds) resolve to distinct origin meshes when
		// rest positions happen to coincide.
		val usedOriginForBucket = HashMap<Triple<String, SeamKey, List<Int>>, HashSet<String>>()

		for (item in comp) {
			val mesh = item.mesh
			val inf = item.influence
			val src = inf.source as? InfluenceSource.DeformerChain ?: return null
			val seamKey = SeamKey(inf.order, inf.groupId!!)
			val baseA = mesh.geometry?.positions?.shared() ?: return null
			val countA = baseA.size / 2
			val sparse = inf.vertexIndices.shared()
			val isSparse = sparse.isNotEmpty()
			val n = if (isSparse) sparse.size else countA
			val wArr = inf.weights.shared()
			val restA = inf.sourceRestPositions?.shared()
			val chIds =
				(
					inf.intensityChannels.map { channelIdOf(DynamicIntensity(it, 1f, emptyList())) } +
						inf.intensityModulators.map { channelIdOf(DynamicIntensity(it.track, it.base, it.shapes)) }
				).sorted()
			val scale = inf.intensity

			val bucketId = Triple(mesh.id, seamKey, chIds)
			val alreadyUsedOrigins = usedOriginForBucket.getOrPut(bucketId) { HashSet() }

			val activeEntries = ArrayList<Int>(n)
			for (i in 0 until n) {
				if (i >= wArr.size) break
				val w = wArr[i] * scale
				if (abs(w) < WEIGHT_EPS) continue
				val vA = if (isSparse) sparse[i] else i
				if (vA !in 0 until countA) continue
				activeEntries.add(i)
			}
			if (activeEntries.isEmpty()) continue

			// Choose best matching real mesh in allMeshes (if any).
			val matchedMesh = pickOriginMeshForInfluence(
				ownerMesh = mesh,
				inf = inf,
				activeEntries = activeEntries,
				seamKey = seamKey,
				allMeshes = allMeshes,
				compMeshIds = compMeshIds,
				sameKeyMeshes = meshesBySeamKey[seamKey].orEmpty(),
				alreadyUsedOrigins = alreadyUsedOrigins,
				mutatedVertices = mutatedVertices,
			)

			val meshEntries = resolvedByMesh.getOrPut(mesh.id) { ArrayList() }
			val keyEntries = resolvedByKey.getOrPut(seamKey) { ArrayList() }

			if (matchedMesh != null) {
				alreadyUsedOrigins.add(matchedMesh.first.id)
				val (originMesh, vertByEntry) = matchedMesh
				for (i in activeEntries) {
					val vA = if (isSparse) sparse[i] else i
					val w = wArr[i] * scale
					val vOrig = vertByEntry[i] ?: return null
					val entry = ResolvedEntry(vA, w, OriginRef.MeshVertex(originMesh.id, vOrig), chIds, seamKey)
					meshEntries.add(entry)
					keyEntries.add(mesh.id to entry)
				}
			} else {
				for (i in activeEntries) {
					val vA = if (isSparse) sparse[i] else i
					val w = wArr[i] * scale
					val rx = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2] else baseA[vA * 2]
					val ry = if (restA != null && i * 2 + 1 < restA.size) restA[i * 2 + 1] else baseA[vA * 2 + 1]
					val ext = internExternal(seamKey, src.deformerId, rx, ry, inf, i, mesh)
					val entry = ResolvedEntry(vA, w, ext, chIds, seamKey)
					meshEntries.add(entry)
					keyEntries.add(mesh.id to entry)
				}
			}
		}

		// Build initial target symbolic expressions T(meshId, v) and working state E(meshId, v).
		val targetState = HashMap<Pair<String, Int>, Map<SymTerm, Float>>()
		val state = HashMap<Pair<String, Int>, MutableMap<SymTerm, Float>>()
		for ((meshId, entries) in resolvedByMesh) {
			val byVert = entries.groupBy { it.targetVertex }
			for ((v, vEntries) in byVert) {
				val selfRef = OriginRef.MeshVertex(meshId, v)
				val expr = LinkedHashMap<SymTerm, Float>()
				expr[SymTerm(selfRef, emptyList())] = 1f
				for (e in vEntries) {
					addTerm(expr, SymTerm(e.origin, e.channelIds), e.weight)
					addTerm(expr, SymTerm(selfRef, e.channelIds), -e.weight)
				}
				targetState[meshId to v] = expr.toMap()
				state[meshId to v] = expr
			}
		}

		fun exprOf(meshId: String, v: Int): MutableMap<SymTerm, Float> =
			state.getOrPut(meshId to v) {
				LinkedHashMap<SymTerm, Float>().apply {
					put(SymTerm(OriginRef.MeshVertex(meshId, v), emptyList()), 1f)
				}
			}

		fun isIdentityExpr(meshId: String, v: Int): Boolean {
			val expr = state[meshId to v] ?: return true
			val selfTerm = SymTerm(OriginRef.MeshVertex(meshId, v), emptyList())
			if (expr.size != 1) return false
			val w = expr[selfTerm] ?: return false
			return abs(w - 1f) <= SOLVE_TOL
		}

		fun exprContainsOrigin(meshId: String, v: Int, origin: OriginRef): Boolean {
			val expr = state[meshId to v] ?: return false
			return expr.keys.any { it.origin == origin }
		}

		val sortedKeys = resolvedByKey.keys.sorted()
		val unwoundSeamsReversed = ArrayList<Triple<SeamKey, Int, Triple<String, String, List<CubismSeamPair>>>>()
		val extProxyIdByGroupKey = HashMap<String, String>()
		val localExistingIds = HashSet(existingMeshIds)
		val createdProxies = ArrayList<Mesh>()

		fun proxyIdForExternalGroup(groupKey: String): String {
			extProxyIdByGroupKey[groupKey]?.let { return it }
			val specs = externalGroupSpecs[groupKey] ?: error("Missing external group $groupKey")
			val baseTag = groupKey.replace(Regex("[^A-Za-z0-9_]"), "_")
			val proxyId = uniqueProxyId(localExistingIds, "ext_$baseTag", createdProxies.size)
			localExistingIds.add(proxyId)
			extProxyIdByGroupKey[groupKey] = proxyId
			// Build proxy mesh for this external group (if all vertices share one sourceInfluence, preserve its offsets/shapes;
			// otherwise construct per-vertex offsets/shapes cleanly).
			val firstSpec = specs[0]
			val restXs = FloatArray(specs.size) { specs[it].restX }
			val restYs = FloatArray(specs.size) { specs[it].restY }
			val sameInf = specs.all { it.sourceInfluence === firstSpec.sourceInfluence }
			val proxyMesh = if (sameInf) {
				buildProxyMesh(
					proxyId = proxyId,
					deformerId = firstSpec.deformerId,
					restXs = restXs,
					restYs = restYs,
					sourceInfluence = firstSpec.sourceInfluence,
					origEntryIndices = IntArray(specs.size) { specs[it].sourceEntryIndex },
					page = firstSpec.referencePage,
					tile = firstSpec.referenceTile,
					textureSource = firstSpec.referenceMeshId,
				)
			} else {
				buildCombinedExternalProxyMesh(proxyId, specs)
			}
			createdProxies.add(proxyMesh)
			return proxyId
		}

		// Precompute which meshes have lower-order influences originating from other meshes (used to
		// disambiguate singular static seams where wA + wB == 1).
		// When a lower-order seam key has a reciprocal pair (u <-> v), any third mesh w with only a
		// one-way entry under that key inherited u/v transitively through a higher-order seam and
		// must NOT be treated as a direct lower-order participant of that key.
		val lowerOrderPartnersByMesh = HashMap<Pair<SeamKey, String>, Set<String>>()
		for (idx in sortedKeys.indices) {
			val key = sortedKeys[idx]
			val earlier = HashMap<String, HashSet<String>>()
			for (j in 0 until idx) {
				val entriesJ = resolvedByKey[sortedKeys[j]].orEmpty()
				val directed = HashSet<Pair<String, String>>()
				for ((mId, e) in entriesJ) {
					val oMesh = (e.origin as? OriginRef.MeshVertex)?.meshId ?: continue
					if (oMesh != mId) directed.add(mId to oMesh)
				}
				val reciprocal = directed.filter { (a, b) -> (b to a) in directed }
				val directEdges = if (reciprocal.isNotEmpty()) reciprocal else directed.toList()
				for ((a, b) in directEdges) {
					earlier.getOrPut(a) { HashSet() }.add(b)
					earlier.getOrPut(b) { HashSet() }.add(a)
				}
			}
			for ((mId, set) in earlier) {
				lowerOrderPartnersByMesh[key to mId] = set
			}
		}

		// Backward unwind from highest SeamKey down to lowest SeamKey.
		for (keyIdx in sortedKeys.indices.reversed()) {
			val curKey = sortedKeys[keyIdx]
			val keyEntries = resolvedByKey[curKey].orEmpty()

			// Filter to entries whose owning mesh vertex is STILL non-identity AND still contains e.origin.
			val activeEntries = keyEntries.filter { (mId, e) ->
				!isIdentityExpr(mId, e.targetVertex) && exprContainsOrigin(mId, e.targetVertex, e.origin)
			}
			if (activeEntries.isEmpty()) continue

			// Identify the channel of this seam (minimum channelIds.size among active entries).
			val minChSize = activeEntries.minOf { it.second.channelIds.size }
			if (minChSize > 1) return null
			val chId = if (minChSize == 0) {
				-1
			} else {
				val chCandidates = activeEntries.filter { it.second.channelIds.size == 1 }
					.map { it.second.channelIds[0] }.distinct()
				if (chCandidates.size != 1) return null
				chCandidates[0]
			}

			// Direct entries for this seam have channelIds.size == minChSize (i.e. direct interaction, not higher cross-terms).
			val directEntries = activeEntries.filter { (_, e) ->
				if (chId < 0) e.channelIds.isEmpty() else e.channelIds.size == 1 && e.channelIds[0] == chId
			}
			if (directEntries.isEmpty()) return null

			// Determine the two endpoints of this seam: either (meshA, meshB) or (meshA, External(groupKey)).
			val ownerMeshes = directEntries.map { it.first }.distinct()
			val meshAId: String
			val partnerMeshId: String?
			val partnerExtGroup: String?

			if (ownerMeshes.size == 2) {
				meshAId = ownerMeshes[0]
				partnerMeshId = ownerMeshes[1]
				partnerExtGroup = null
			} else if (ownerMeshes.size == 1) {
				meshAId = ownerMeshes[0]
				val origMeshIds = directEntries.mapNotNull { (it.second.origin as? OriginRef.MeshVertex)?.meshId }.distinct()
				val origExtGroups = directEntries.mapNotNull { (it.second.origin as? OriginRef.External)?.groupKey }.distinct()
				if (origMeshIds.size == 1 && origExtGroups.isEmpty()) {
					partnerMeshId = origMeshIds[0]
					partnerExtGroup = null
				} else if (origExtGroups.size == 1 && origMeshIds.isEmpty()) {
					partnerMeshId = null
					partnerExtGroup = origExtGroups[0]
				} else {
					return null
				}
			} else {
				return null
			}

			// Collect candidate vertex pairs (vA, vB) and weight hints for this seam.
			val pairSet = LinkedHashSet<Pair<Int, Int>>()
			val hintWA = HashMap<Pair<Int, Int>, Float>()
			val hintWB = HashMap<Pair<Int, Int>, Float>()

			for ((mId, e) in directEntries) {
				if (mId == meshAId) {
					val vB = when (val o = e.origin) {
						is OriginRef.MeshVertex -> if (o.meshId == partnerMeshId) o.vertex else continue
						is OriginRef.External -> if (o.groupKey == partnerExtGroup) o.vertex else continue
					}
					val pair = e.targetVertex to vB
					pairSet.add(pair)
					hintWA[pair] = (hintWA[pair] ?: 0f) + e.weight
				} else if (mId == partnerMeshId) {
					val o = e.origin as? OriginRef.MeshVertex ?: continue
					if (o.meshId != meshAId) continue
					val pair = o.vertex to e.targetVertex
					pairSet.add(pair)
					hintWB[pair] = (hintWB[pair] ?: 0f) + e.weight
				}
			}
			// Recover indirect pairs where one side's vertex had already been replaced 100% by a
			// lower-order seam (so its terms were tagged with the earlier seam's group/order
			// rather than curKey).
			if (partnerMeshId != null) {
				val pairedA = pairSet.mapTo(HashSet()) { it.first }
				val pairedB = pairSet.mapTo(HashSet()) { it.second }
				val originsToB = HashMap<OriginRef, ArrayList<Int>>()
				val originsToA = HashMap<OriginRef, ArrayList<Int>>()
				for ((mv, expr) in state) {
					val (mId, v) = mv
					if (mId == partnerMeshId) {
						for (term in expr.keys) {
							originsToB.getOrPut(term.origin) { ArrayList() }.add(v)
						}
					} else if (mId == meshAId) {
						for (term in expr.keys) {
							originsToA.getOrPut(term.origin) { ArrayList() }.add(v)
						}
					}
				}
				if (chId >= 0) {
					val indirectA = state.keys.filter { (mId, v) ->
						mId == meshAId && v !in pairedA && maxChannelDegree(state[mId to v].orEmpty(), chId) >= 1
					}
					for ((_, vA) in indirectA) {
						val exprA = state[meshAId to vA] ?: continue
						val selfRefA = OriginRef.MeshVertex(meshAId, vA)
						val candBs = LinkedHashSet<Int>()
						for (term in exprA.keys) {
							if (chId in term.channels && term.origin != selfRefA) {
								originsToB[term.origin]?.let { candBs.addAll(it) }
							}
						}
						val orderedBs = candBs.sortedBy { if (it in pairedB) 1 else 0 }
						val matchedB = orderedBs.firstOrNull { vB ->
							val exprB = exprOf(partnerMeshId, vB)
							unwindDynamicPair(exprA, exprB, chId, 0f, 0f, false) != null
						}
						if (matchedB != null) {
							pairSet.add(vA to matchedB)
							pairedA.add(vA)
							pairedB.add(matchedB)
						}
					}
					val indirectB = state.keys.filter { (mId, v) ->
						mId == partnerMeshId && v !in pairedB && maxChannelDegree(state[mId to v].orEmpty(), chId) >= 1
					}
					for ((_, vB) in indirectB) {
						val exprB = state[partnerMeshId to vB] ?: continue
						val selfRefB = OriginRef.MeshVertex(partnerMeshId, vB)
						val candAs = LinkedHashSet<Int>()
						for (term in exprB.keys) {
							if (chId in term.channels && term.origin != selfRefB) {
								originsToA[term.origin]?.let { candAs.addAll(it) }
							}
						}
						val orderedAs = candAs.sortedBy { if (it in pairedA) 1 else 0 }
						val matchedA = orderedAs.firstOrNull { vA ->
							val exprA = exprOf(meshAId, vA)
							unwindDynamicPair(exprA, exprB, chId, 0f, 0f, false) != null
						}
						if (matchedA != null) {
							pairSet.add(matchedA to vB)
							pairedA.add(matchedA)
							pairedB.add(vB)
						}
					}
				} else {
					// Static seam (chId < 0): recover one-way indirect pairs where vertex A (or B)
					// was pulled toward a partner vertex that had already been 100% replaced by a
					// lower-order seam, leaving exprA == (1 - wA) * idA + wA * exprB with no direct
					// reference to partnerMeshId.
					fun matchesStaticOneWay(
						exprTarget: Map<SymTerm, Float>,
						selfRef: OriginRef,
						exprPartner: Map<SymTerm, Float>,
					): Boolean {
						if (exprPartner.keys.any { it.origin == selfRef }) return false
						val idSelf = mapOf(SymTerm(selfRef, emptyList()) to 1f)
						val w = solveScalarRatio(subtractExpr(exprTarget, idSelf), subtractExpr(exprPartner, idSelf))
							?: return false
						if (!w.isFinite() || w <= WEIGHT_EPS || w > 1f + SOLVE_TOL) return false
						val recon = applySymbolicSeamStep(idSelf, exprPartner, w, -1)
						return maxExprError(recon, exprTarget) <= SOLVE_TOL
					}

					val indirectA = state.keys.filter { (mId, v) ->
						mId == meshAId && v !in pairedA && !isIdentityExpr(mId, v)
					}
					for ((_, vA) in indirectA) {
						val exprA = state[meshAId to vA] ?: continue
						if (exprA.keys.any { it.channels.isNotEmpty() }) continue
						val selfRefA = OriginRef.MeshVertex(meshAId, vA)
						val candBs = LinkedHashSet<Int>()
						for (term in exprA.keys) {
							if (term.origin != selfRefA) {
								originsToB[term.origin]?.let { candBs.addAll(it) }
							}
						}
						val orderedBs = candBs.sortedBy { if (it in pairedB) 1 else 0 }
						val matchedB = orderedBs.firstOrNull { vB ->
							val exprB = exprOf(partnerMeshId, vB)
							!isIdentityExpr(partnerMeshId, vB) && matchesStaticOneWay(exprA, selfRefA, exprB)
						}
						if (matchedB != null) {
							pairSet.add(vA to matchedB)
							pairedA.add(vA)
							pairedB.add(matchedB)
						}
					}
					val indirectB = state.keys.filter { (mId, v) ->
						mId == partnerMeshId && v !in pairedB && !isIdentityExpr(mId, v)
					}
					for ((_, vB) in indirectB) {
						val exprB = state[partnerMeshId to vB] ?: continue
						if (exprB.keys.any { it.channels.isNotEmpty() }) continue
						val selfRefB = OriginRef.MeshVertex(partnerMeshId, vB)
						val candAs = LinkedHashSet<Int>()
						for (term in exprB.keys) {
							if (term.origin != selfRefB) {
								originsToA[term.origin]?.let { candAs.addAll(it) }
							}
						}
						val orderedAs = candAs.sortedBy { if (it in pairedA) 1 else 0 }
						val matchedA = orderedAs.firstOrNull { vA ->
							val exprA = exprOf(meshAId, vA)
							!isIdentityExpr(meshAId, vA) && matchesStaticOneWay(exprB, selfRefB, exprA)
						}
						if (matchedA != null) {
							pairSet.add(matchedA to vB)
							pairedA.add(matchedA)
							pairedB.add(vB)
						}
					}
				}
			}
			if (pairSet.isEmpty()) return null

			val solvedPairs = ArrayList<CubismSeamPair>(pairSet.size)
			for (pair in pairSet) {
				val (vA, vB) = pair
				val exprA = exprOf(meshAId, vA)

				if (partnerExtGroup != null) {
					val extRef = OriginRef.External(partnerExtGroup, vB)
					val extIdentity = mapOf(SymTerm(extRef, emptyList()) to 1f)
					val solved = unwindPair(
						exprA = exprA,
						exprB = extIdentity,
						refA = OriginRef.MeshVertex(meshAId, vA),
						refB = extRef,
						chId = chId,
						hintWA = hintWA[pair] ?: 0f,
						hintWB = 0f,
						bIsFixedIdentity = true,
						aHasLowerOrder = false,
						bHasLowerOrder = false,
						aLowerOrigins = emptySet(),
						bLowerOrigins = emptySet(),
					) ?: return null
					state[meshAId to vA] = solved.preA
					if (abs(solved.wA) >= WEIGHT_EPS) {
						solvedPairs.add(CubismSeamPair(vA, vB, solved.wA, 0f))
					}
				} else {
					val meshBId = partnerMeshId!!
					val exprB = exprOf(meshBId, vB)
					val aLower = lowerOrderPartnersByMesh[curKey to meshAId].orEmpty()
					val bLower = lowerOrderPartnersByMesh[curKey to meshBId].orEmpty()
					val solved = unwindPair(
						exprA = exprA,
						exprB = exprB,
						refA = OriginRef.MeshVertex(meshAId, vA),
						refB = OriginRef.MeshVertex(meshBId, vB),
						chId = chId,
						hintWA = hintWA[pair] ?: 0f,
						hintWB = hintWB[pair] ?: 0f,
						bIsFixedIdentity = false,
						aHasLowerOrder = aLower.isNotEmpty(),
						bHasLowerOrder = bLower.isNotEmpty(),
						aLowerOrigins = aLower,
						bLowerOrigins = bLower,
					) ?: return null
					state[meshAId to vA] = solved.preA
					state[meshBId to vB] = solved.preB
					if (abs(solved.wA) >= WEIGHT_EPS || abs(solved.wB) >= WEIGHT_EPS) {
						solvedPairs.add(CubismSeamPair(vA, vB, solved.wA, solved.wB))
					}
				}
			}

			if (solvedPairs.isNotEmpty()) {
				val resolvedMeshB = partnerMeshId ?: proxyIdForExternalGroup(partnerExtGroup!!)
				unwoundSeamsReversed.add(Triple(curKey, chId, Triple(meshAId, resolvedMeshB, solvedPairs)))
			}
		}

		// Every vertex in the component must have unwound back to pure identity!
		for ((mv, _) in targetState) {
			if (!isIdentityExpr(mv.first, mv.second)) return null
		}
		if (unwoundSeamsReversed.isEmpty()) return null

		// Reverse to ascending evaluation order and build CubismSeamRecords.
		val forwardList = unwoundSeamsReversed.asReversed()
		val proxyToExtGroup = extProxyIdByGroupKey.entries.associate { (k, v) -> v to k }

		// Exact forward symbolic verification: simulate forwardList from pure identities and confirm
		// every vertex matches targetState within SOLVE_TOL!
		val simState = HashMap<Pair<String, Int>, MutableMap<SymTerm, Float>>()
		fun simExprOf(meshId: String, v: Int): Map<SymTerm, Float> {
			val extGroup = proxyToExtGroup[meshId]
			if (extGroup != null) {
				return mapOf(SymTerm(OriginRef.External(extGroup, v), emptyList()) to 1f)
			}
			return simState.getOrPut(meshId to v) {
				LinkedHashMap<SymTerm, Float>().apply {
					put(SymTerm(OriginRef.MeshVertex(meshId, v), emptyList()), 1f)
				}
			}
		}
		for ((_, chId, seamSpec) in forwardList) {
			val (mA, mB, pairs) = seamSpec
			for (p in pairs) {
				val snapA = simExprOf(mA, p.vertexA).toMap()
				val snapB = simExprOf(mB, p.vertexB).toMap()
				if (abs(p.weightA) >= WEIGHT_EPS && mA !in proxyToExtGroup) {
					simState[mA to p.vertexA] = applySymbolicSeamStep(snapA, snapB, p.weightA, chId)
				}
				if (abs(p.weightB) >= WEIGHT_EPS && mB !in proxyToExtGroup) {
					simState[mB to p.vertexB] = applySymbolicSeamStep(snapB, snapA, p.weightB, chId)
				}
			}
		}
		for ((mv, expected) in targetState) {
			val actual = simState[mv] ?: mapOf(SymTerm(OriginRef.MeshVertex(mv.first, mv.second), emptyList()) to 1f)
			if (maxExprError(expected, actual) > SOLVE_TOL) return null
		}

		val outSeams = forwardList.map { (key, chId, seamSpec) ->
			val (mA, mB, pairs) = seamSpec
			val dyn = if (chId >= 0) channelList[chId] else null
			CubismSeamRecord(
				id = key.groupId,
				meshA = mA,
				meshB = mB,
				pairs = pairs,
				channels = channelsOf(Channel.GLUE_INTENSITY to dyn?.track),
				intensity = dyn?.base ?: 1f,
				shapes = dyn?.shapes.orEmpty(),
			)
		}
		return ReconstructedComponent(outSeams, createdProxies)
	}

	private data class UnwoundPair(
		val wA: Float,
		val wB: Float,
		val preA: MutableMap<SymTerm, Float>,
		val preB: MutableMap<SymTerm, Float>,
	)

	private fun unwindPair(
		exprA: Map<SymTerm, Float>,
		exprB: Map<SymTerm, Float>,
		refA: OriginRef,
		refB: OriginRef,
		chId: Int,
		hintWA: Float,
		hintWB: Float,
		bIsFixedIdentity: Boolean,
		aHasLowerOrder: Boolean,
		bHasLowerOrder: Boolean,
		aLowerOrigins: Set<String>,
		bLowerOrigins: Set<String>,
	): UnwoundPair? {
		if (chId >= 0) {
			return unwindDynamicPair(exprA, exprB, chId, hintWA, hintWB, bIsFixedIdentity)
		}
		return unwindStaticPair(
			exprA, exprB, refA, refB, hintWA, hintWB, bIsFixedIdentity,
			aHasLowerOrder, bHasLowerOrder, aLowerOrigins, bLowerOrigins,
		)
	}

	private fun unwindDynamicPair(
		exprA: Map<SymTerm, Float>,
		exprB: Map<SymTerm, Float>,
		chId: Int,
		hintWA: Float,
		hintWB: Float,
		bIsFixedIdentity: Boolean,
	): UnwoundPair? {
		val maxDegA = maxChannelDegree(exprA, chId)
		val maxDegB = if (bIsFixedIdentity) 0 else maxChannelDegree(exprB, chId)
		val maxDeg = maxOf(maxDegA, maxDegB)
		if (maxDeg == 0) {
			return UnwoundPair(0f, 0f, LinkedHashMap(exprA), LinkedHashMap(exprB))
		}
		if (maxDeg == 1) {
			val baseA = LinkedHashMap<SymTerm, Float>()
			val dynA = LinkedHashMap<SymTerm, Float>()
			splitByChannelOnce(exprA, chId, baseA, dynA)
			val baseB = LinkedHashMap<SymTerm, Float>()
			val dynB = LinkedHashMap<SymTerm, Float>()
			if (bIsFixedIdentity) {
				baseB.putAll(exprB)
			} else {
				splitByChannelOnce(exprB, chId, baseB, dynB)
			}
			val diffBA = subtractExpr(baseB, baseA)
			val wA = solveScalarRatio(dynA, diffBA) ?: return null
			val wB = if (bIsFixedIdentity) {
				0f
			} else {
				val diffAB = subtractExpr(baseA, baseB)
				solveScalarRatio(dynB, diffAB) ?: return null
			}
			return UnwoundPair(wA, wB, baseA, baseB)
		}

		// Degree >= 2 in the SAME channel (two chained seams sharing an identical KeyGrid<ChannelValue>).
		// A_d = a_d + wA * (b_{d-1} - a_{d-1}), B_d = b_d + wB * (a_{d-1} - b_{d-1}), with a_0 = A_0, b_0 = B_0
		// and a_{maxDeg} = b_{maxDeg} = 0.
		val polyA = splitByChannelDegree(exprA, chId, maxDeg)
		val polyB = if (bIsFixedIdentity) {
			Array<Map<SymTerm, Float>>(maxDeg + 1) { if (it == 0) exprB else emptyMap() }
		} else {
			splitByChannelDegree(exprB, chId, maxDeg)
		}

		fun tryWeights(wA: Float, wB: Float): UnwoundPair? {
			if (!wA.isFinite() || !wB.isFinite()) return null
			val prePolyA = Array<MutableMap<SymTerm, Float>>(maxDeg + 1) { LinkedHashMap() }
			val prePolyB = Array<MutableMap<SymTerm, Float>>(maxDeg + 1) { LinkedHashMap() }
			prePolyA[0].putAll(polyA[0])
			prePolyB[0].putAll(polyB[0])
			for (d in 1..maxDeg) {
				val diffBA = subtractExpr(prePolyB[d - 1], prePolyA[d - 1])
				prePolyA[d] = addScaledExpr(polyA[d], diffBA, -wA)
				if (bIsFixedIdentity) {
					prePolyB[d] = LinkedHashMap()
				} else {
					val diffAB = subtractExpr(prePolyA[d - 1], prePolyB[d - 1])
					prePolyB[d] = addScaledExpr(polyB[d], diffAB, -wB)
				}
			}
			if (maxAbsCoeff(prePolyA[maxDeg]) > SOLVE_TOL || maxAbsCoeff(prePolyB[maxDeg]) > SOLVE_TOL) return null
			val outA = recombineChannelPoly(prePolyA, chId, maxDeg - 1)
			val outB = if (bIsFixedIdentity) LinkedHashMap(exprB) else recombineChannelPoly(prePolyB, chId, maxDeg - 1)
			return UnwoundPair(wA, wB, outA, outB)
		}

		val candWAs = linkedSetOf(hintWA, 0f)
		val candWBs = if (bIsFixedIdentity) linkedSetOf(0f) else linkedSetOf(hintWB, 0f)
		for (wA in candWAs) {
			for (wB in candWBs) {
				tryWeights(wA, wB)?.let { return it }
			}
		}
		return null
	}

	private fun unwindStaticPair(
		exprA: Map<SymTerm, Float>,
		exprB: Map<SymTerm, Float>,
		refA: OriginRef,
		refB: OriginRef,
		hintWA: Float,
		hintWB: Float,
		bIsFixedIdentity: Boolean,
		aHasLowerOrder: Boolean,
		bHasLowerOrder: Boolean,
		aLowerOrigins: Set<String>,
		bLowerOrigins: Set<String>,
	): UnwoundPair? {
		val idA = mapOf(SymTerm(refA, emptyList()) to 1f)
		val idB = mapOf(SymTerm(refB, emptyList()) to 1f)

		if (bIsFixedIdentity) {
			val wA = exprA[SymTerm(refB, emptyList())] ?: 0f
			if (abs(1f - wA) <= 1e-5f) {
				return if (maxExprError(exprA, idB) <= SOLVE_TOL) {
					UnwoundPair(1f, 0f, LinkedHashMap(idA), LinkedHashMap(idB))
				} else null
			}
			val preA = scaleExpr(addScaledExpr(exprA, idB, -wA), 1f / (1f - wA))
			return UnwoundPair(wA, 0f, preA, LinkedHashMap(idB))
		}

		// Hypothesis 1: S_B == idB (side B had no earlier seam on this vertex).
		fun trySideBUnmodified(): UnwoundPair? {
			val termB = SymTerm(refB, emptyList())
			val wACands = LinkedHashSet<Float>()
			wACands.add(exprA[termB] ?: 0f)
			if (abs(hintWA) >= WEIGHT_EPS) wACands.add(hintWA)
			for (wA in wACands) {
				if (!wA.isFinite()) continue
				if (abs(1f - wA) > 1e-5f) {
					val preA = scaleExpr(addScaledExpr(exprA, idB, -wA), 1f / (1f - wA))
					val wB = solveScalarRatio(subtractExpr(exprB, idB), subtractExpr(preA, idB)) ?: continue
					val reconA = applySymbolicSeamStep(preA, idB, wA, -1)
					val reconB = applySymbolicSeamStep(idB, preA, wB, -1)
					if (maxExprError(reconA, exprA) <= SOLVE_TOL && maxExprError(reconB, exprB) <= SOLVE_TOL) {
						return UnwoundPair(wA, wB, preA, LinkedHashMap(idB))
					}
				} else if (maxExprError(exprA, idB) <= SOLVE_TOL) {
					if (maxExprError(exprB, idB) <= SOLVE_TOL) {
						return UnwoundPair(1f, 0f, LinkedHashMap(idA), LinkedHashMap(idB))
					}
					val wBCands = linkedSetOf(1f - (exprB[termB] ?: 0f), hintWB).filter { abs(it) > 1e-5f }
					for (wB in wBCands) {
						val preA = scaleExpr(addScaledExpr(exprB, idB, -(1f - wB)), 1f / wB)
						val reconB = applySymbolicSeamStep(idB, preA, wB, -1)
						if (maxExprError(reconB, exprB) <= SOLVE_TOL) {
							return UnwoundPair(1f, wB, preA, LinkedHashMap(idB))
						}
					}
				}
			}
			return null
		}

		// Hypothesis 2: S_A == idA (side A had no earlier seam on this vertex).
		fun trySideAUnmodified(): UnwoundPair? {
			val termA = SymTerm(refA, emptyList())
			val wBCands = LinkedHashSet<Float>()
			wBCands.add(exprB[termA] ?: 0f)
			if (abs(hintWB) >= WEIGHT_EPS) wBCands.add(hintWB)
			for (wB in wBCands) {
				if (!wB.isFinite()) continue
				if (abs(1f - wB) > 1e-5f) {
					val preB = scaleExpr(addScaledExpr(exprB, idA, -wB), 1f / (1f - wB))
					val wA = solveScalarRatio(subtractExpr(exprA, idA), subtractExpr(preB, idA)) ?: continue
					val reconA = applySymbolicSeamStep(idA, preB, wA, -1)
					val reconB = applySymbolicSeamStep(preB, idA, wB, -1)
					if (maxExprError(reconA, exprA) <= SOLVE_TOL && maxExprError(reconB, exprB) <= SOLVE_TOL) {
						return UnwoundPair(wA, wB, LinkedHashMap(idA), preB)
					}
				} else if (maxExprError(exprB, idA) <= SOLVE_TOL) {
					if (maxExprError(exprA, idA) <= SOLVE_TOL) {
						return UnwoundPair(0f, 1f, LinkedHashMap(idA), LinkedHashMap(idB))
					}
					val wACands = linkedSetOf(1f - (exprA[termA] ?: 0f), hintWA).filter { abs(it) > 1e-5f }
					for (wA in wACands) {
						val preB = scaleExpr(addScaledExpr(exprA, idA, -(1f - wA)), 1f / wA)
						val reconA = applySymbolicSeamStep(idA, preB, wA, -1)
						if (maxExprError(reconA, exprA) <= SOLVE_TOL) {
							return UnwoundPair(wA, 1f, LinkedHashMap(idA), preB)
						}
					}
				}
			}
			return null
		}

		fun originsConsistentWithLower(pre: Map<SymTerm, Float>, selfRef: OriginRef, allowedPartners: Set<String>): Boolean {
			val selfMesh = (selfRef as? OriginRef.MeshVertex)?.meshId
			for (term in pre.keys) {
				if (term.origin == selfRef && term.channels.isEmpty()) continue
				val oMesh = (term.origin as? OriginRef.MeshVertex)?.meshId ?: continue
				if (oMesh != selfMesh && oMesh !in allowedPartners) return false
			}
			return true
		}

		// Decide order between Hypothesis 1 (S_B == idB) and Hypothesis 2 (S_A == idA).
		val solB = trySideBUnmodified()
		val solA = trySideAUnmodified()
		if (solB != null && solA != null) {
			val bConsistent = !bHasLowerOrder && originsConsistentWithLower(solB.preA, refA, aLowerOrigins)
			val aConsistent = !aHasLowerOrder && originsConsistentWithLower(solA.preB, refB, bLowerOrigins)
			if (bConsistent && !aConsistent) return solB
			if (aConsistent && !bConsistent) return solA
			if (!bHasLowerOrder && aHasLowerOrder) return solB
			if (!aHasLowerOrder && bHasLowerOrder) return solA
			return solB
		}
		if (solB != null) return solB
		if (solA != null) return solA

		// Hypothesis 3: One-sided static seam (wA == 0 or wB == 0) where BOTH sides may have prior seams.
		if (abs(hintWA) < WEIGHT_EPS) {
			val preA = LinkedHashMap(exprA)
			val wB = solveScalarRatio(subtractExpr(exprB, preA), subtractExpr(idB, preA))
			if (wB != null) {
				val candW = 1f - wB
				if (abs(1f - candW) > 1e-5f) {
					val preB = scaleExpr(addScaledExpr(exprB, preA, -candW), 1f / (1f - candW))
					return UnwoundPair(0f, candW, preA, preB)
				}
			}
		}
		if (abs(hintWB) < WEIGHT_EPS) {
			val preB = LinkedHashMap(exprB)
			val wA = solveScalarRatio(subtractExpr(exprA, preB), subtractExpr(idA, preB))
			if (wA != null) {
				val candW = 1f - wA
				if (abs(1f - candW) > 1e-5f) {
					val preA = scaleExpr(addScaledExpr(exprA, preB, -candW), 1f / (1f - candW))
					return UnwoundPair(candW, 0f, preA, preB)
				}
			}
		}

		// Hypothesis 4: Non-singular 2x2 inversion when both sides have prior seams and wA + wB != 1.
		val det = 1f - hintWA - hintWB
		if (abs(det) > 1e-4f) {
			val preA = scaleExpr(addScaledExpr(scaleExpr(exprA, 1f - hintWB), exprB, -hintWA), 1f / det)
			val preB = scaleExpr(addScaledExpr(scaleExpr(exprB, 1f - hintWA), exprA, -hintWB), 1f / det)
			val reconA = applySymbolicSeamStep(preA, preB, hintWA, -1)
			val reconB = applySymbolicSeamStep(preB, preA, hintWB, -1)
			if (maxExprError(reconA, exprA) <= SOLVE_TOL && maxExprError(reconB, exprB) <= SOLVE_TOL) {
				return UnwoundPair(hintWA, hintWB, preA, preB)
			}
		}
		return null
	}

	private fun buildCombinedExternalProxyMesh(proxyId: String, specs: List<ExternalVertexSpec>): Mesh {
		val activeCount = specs.size
		val proxyVertCount = maxOf(activeCount, 3)
		val proxyPos = FloatArray(proxyVertCount * 2)
		val proxyUvs = FloatArray(proxyVertCount * 2)
		for (i in 0 until activeCount) {
			proxyPos[i * 2] = specs[i].restX
			proxyPos[i * 2 + 1] = specs[i].restY
		}
		for (i in activeCount until proxyVertCount) {
			proxyPos[i * 2] = proxyPos[0]
			proxyPos[i * 2 + 1] = proxyPos[1]
		}
		val first = specs[0]
		val refGrid = specs.firstNotNullOfOrNull { it.sourceInfluence.localOffsets }
		val proxyOffsets = refGrid?.let { grid ->
			KeyGrid(
				grid.axes,
				grid.cells.mapIndexed { cellIdx, cell ->
					val outD = FloatArray(proxyVertCount * 2)
					for (i in 0 until activeCount) {
						val sGrid = specs[i].sourceInfluence.localOffsets ?: continue
						val sCell = sGrid.cells.getOrNull(cellIdx) ?: continue
						val srcD = sCell.form.deltas.shared()
						val oi = specs[i].sourceEntryIndex
						if (oi * 2 + 1 < srcD.size) {
							outD[i * 2] = srcD[oi * 2]
							outD[i * 2 + 1] = srcD[oi * 2 + 1]
						}
					}
					cell.copy(form = cell.form.copy(deltas = Floats.wrap(outD)))
				},
			)
		}
		val shapesByParam = LinkedHashMap<String, BlendBinding<MeshShape>>()
		for (s in specs) {
			for (b in s.sourceInfluence.localShapes) {
				shapesByParam.putIfAbsent(b.parameter, b)
			}
		}
		val proxyShapes = shapesByParam.values.map { refBinding ->
			refBinding.copy(
				shapes = refBinding.shapes.mapIndexed { shapeIdx, shape ->
					shape?.let { s ->
						val outD = FloatArray(proxyVertCount * 2)
						for (i in 0 until activeCount) {
							val sb = specs[i].sourceInfluence.localShapes.firstOrNull { it.parameter == refBinding.parameter } ?: continue
							val sShape = sb.shapes.getOrNull(shapeIdx) ?: continue
							val srcD = sShape.deltas.shared()
							val oi = specs[i].sourceEntryIndex
							if (oi * 2 + 1 < srcD.size) {
								outD[i * 2] = srcD[oi * 2]
								outD[i * 2 + 1] = srcD[oi * 2 + 1]
							}
						}
						s.copy(
							deltas = Floats.wrap(outD),
							drawOrder = 0f,
							opacity = 0f,
							multiply = Rgb.White,
							screen = Rgb.Black,
						)
					}
				},
			)
		}
		return Mesh(
			id = proxyId,
			name = proxyId,
			parent = first.deformerId,
			geometry = MeshGeometry(Floats.wrap(proxyPos), Floats.wrap(proxyUvs), Ints.wrap(intArrayOf(0, 1, 2))),
			offsets = proxyOffsets ?: if (first.deformerId != null) KeyGrid.single(MeshOffsets(Floats.wrap(FloatArray(proxyVertCount * 2)))) else null,
			shapes = proxyShapes,
			opacity = 0f,
			drawOrder = 0f,
			culling = false,
			visible = true,
			selectable = false,
			page = first.referencePage,
			tile = first.referenceTile,
			textureSource = first.referenceMeshId,
		)
	}

	private fun pickOriginMeshForInfluence(
		ownerMesh: Mesh,
		inf: DeformInfluence,
		activeEntries: List<Int>,
		seamKey: SeamKey,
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

	private fun entryDeltaSignature(inf: DeformInfluence, entryIdx: Int): Long {
		var h = 1125899906842597L
		inf.localOffsets?.let { grid ->
			for (cell in grid.cells) {
				val d = cell.form.deltas.shared()
				if (entryIdx * 2 + 1 < d.size) {
					h = h * 31L + (d[entryIdx * 2] * 1000f).roundToInt()
					h = h * 31L + (d[entryIdx * 2 + 1] * 1000f).roundToInt()
				}
			}
		}
		for (b in inf.localShapes) {
			for (s in b.shapes) {
				if (s == null) continue
				val d = s.deltas.shared()
				if (entryIdx * 2 + 1 < d.size) {
					h = h * 31L + (d[entryIdx * 2] * 1000f).roundToInt()
					h = h * 31L + (d[entryIdx * 2 + 1] * 1000f).roundToInt()
				}
			}
		}
		return h
	}

	// ---- Symbolic Expression Algebra Helpers ----

	private fun addTerm(map: MutableMap<SymTerm, Float>, key: SymTerm, delta: Float) {
		if (abs(delta) < WEIGHT_EPS) return
		val next = (map[key] ?: 0f) + delta
		if (abs(next) < WEIGHT_EPS) map.remove(key) else map[key] = next
	}

	private fun applySymbolicSeamStep(
		selfSnap: Map<SymTerm, Float>,
		otherSnap: Map<SymTerm, Float>,
		weight: Float,
		chId: Int,
	): MutableMap<SymTerm, Float> {
		val out = LinkedHashMap<SymTerm, Float>()
		if (chId < 0) {
			val invW = 1f - weight
			for ((k, v) in selfSnap) addTerm(out, k, v * invW)
			for ((k, v) in otherSnap) addTerm(out, k, v * weight)
		} else {
			for ((k, v) in selfSnap) addTerm(out, k, v)
			for ((k, v) in otherSnap) addTerm(out, SymTerm(k.origin, (k.channels + chId).sorted()), v * weight)
			for ((k, v) in selfSnap) addTerm(out, SymTerm(k.origin, (k.channels + chId).sorted()), -v * weight)
		}
		return out
	}

	private fun subtractExpr(a: Map<SymTerm, Float>, b: Map<SymTerm, Float>): MutableMap<SymTerm, Float> {
		val out = LinkedHashMap<SymTerm, Float>(a.size + b.size)
		for ((k, v) in a) addTerm(out, k, v)
		for ((k, v) in b) addTerm(out, k, -v)
		return out
	}

	private fun addScaledExpr(a: Map<SymTerm, Float>, b: Map<SymTerm, Float>, scale: Float): MutableMap<SymTerm, Float> {
		val out = LinkedHashMap<SymTerm, Float>(a.size + b.size)
		for ((k, v) in a) addTerm(out, k, v)
		for ((k, v) in b) addTerm(out, k, v * scale)
		return out
	}

	private fun scaleExpr(a: Map<SymTerm, Float>, scale: Float): MutableMap<SymTerm, Float> {
		val out = LinkedHashMap<SymTerm, Float>(a.size)
		for ((k, v) in a) addTerm(out, k, v * scale)
		return out
	}

	private fun maxAbsCoeff(a: Map<SymTerm, Float>): Float {
		var m = 0f
		for (v in a.values) {
			val av = abs(v)
			if (av > m) m = av
		}
		return m
	}

	private fun maxExprError(a: Map<SymTerm, Float>, b: Map<SymTerm, Float>): Float {
		var maxErr = 0f
		for ((k, v) in a) {
			val d = abs(v - (b[k] ?: 0f))
			if (d > maxErr) maxErr = d
		}
		for ((k, v) in b) {
			if (k in a) continue
			val d = abs(v)
			if (d > maxErr) maxErr = d
		}
		return maxErr
	}

	private fun solveScalarRatio(num: Map<SymTerm, Float>, den: Map<SymTerm, Float>): Float? {
		if (maxAbsCoeff(num) <= SOLVE_TOL) return 0f
		var bestKey: SymTerm? = null
		var bestAbs = 0f
		for ((k, v) in den) {
			val av = abs(v)
			if (av > bestAbs) {
				bestAbs = av
				bestKey = k
			}
		}
		if (bestKey == null || bestAbs < 1e-6f) return null
		val ratio = (num[bestKey] ?: 0f) / den[bestKey]!!
		if (!ratio.isFinite()) return null
		val err = maxExprError(num, scaleExpr(den, ratio))
		return if (err <= SOLVE_TOL) ratio else null
	}

	private fun maxChannelDegree(expr: Map<SymTerm, Float>, chId: Int): Int {
		var maxD = 0
		for ((k, v) in expr) {
			if (abs(v) < WEIGHT_EPS) continue
			var c = 0
			for (id in k.channels) if (id == chId) c++
			if (c > maxD) maxD = c
		}
		return maxD
	}

	private fun splitByChannelOnce(
		expr: Map<SymTerm, Float>,
		chId: Int,
		baseOut: MutableMap<SymTerm, Float>,
		dynOut: MutableMap<SymTerm, Float>,
	) {
		for ((k, v) in expr) {
			val idx = k.channels.indexOf(chId)
			if (idx < 0) {
				addTerm(baseOut, k, v)
			} else {
				val stripped = ArrayList<Int>(k.channels.size - 1)
				for (i in k.channels.indices) if (i != idx) stripped.add(k.channels[i])
				addTerm(dynOut, SymTerm(k.origin, stripped), v)
			}
		}
	}

	private fun splitByChannelDegree(
		expr: Map<SymTerm, Float>,
		chId: Int,
		maxDeg: Int,
	): Array<MutableMap<SymTerm, Float>> {
		val buckets = Array<MutableMap<SymTerm, Float>>(maxDeg + 1) { LinkedHashMap() }
		for ((k, v) in expr) {
			var deg = 0
			val rest = ArrayList<Int>(k.channels.size)
			for (id in k.channels) {
				if (id == chId) deg++ else rest.add(id)
			}
			if (deg in 0..maxDeg) {
				addTerm(buckets[deg], SymTerm(k.origin, rest), v)
			}
		}
		return buckets
	}

	private fun recombineChannelPoly(
		poly: Array<MutableMap<SymTerm, Float>>,
		chId: Int,
		maxDeg: Int,
	): MutableMap<SymTerm, Float> {
		val out = LinkedHashMap<SymTerm, Float>()
		for (d in 0..maxDeg) {
			for ((k, v) in poly[d]) {
				val chs = if (d == 0) k.channels else (k.channels + List(d) { chId }).sorted()
				addTerm(out, SymTerm(k.origin, chs), v)
			}
		}
		return out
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

	// ---- Vertex Position + Offset/Shape Disambiguation (Cluster 5B) ----

	private class VertexDeltaMatcher private constructor(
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

	private data class VertexMatch(
		val vertex: Int,
		val score: Float,
	)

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

	private fun isWithinEps(positions: FloatArray, v: Int, x: Float, y: Float): Boolean {
		if (v < 0 || v * 2 + 1 >= positions.size) return false
		val dx = positions[v * 2] - x
		val dy = positions[v * 2 + 1] - y
		return dx * dx + dy * dy <= POS_MATCH_EPS * POS_MATCH_EPS
	}

	private fun findBestMatchingVertex(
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
