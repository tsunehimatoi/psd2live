/** Exact symbolic reconstruction of chained and multi-dynamic grouped Cubism seams. */
package io.github.psd2live.targets.cubism.compat

import io.github.psd2live.format.model.Channel
import io.github.psd2live.format.model.DeformInfluence
import io.github.psd2live.format.model.InfluenceSource
import io.github.psd2live.format.model.Mesh
import io.github.psd2live.targets.cubism.internal.channelsOf
import io.github.psd2live.targets.cubism.lowering.CubismSeamPair
import io.github.psd2live.targets.cubism.lowering.CubismSeamRecord
import kotlin.math.abs
import kotlin.math.roundToInt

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

internal fun reconstructGroupedSeamChains(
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

private fun tryReconstructComponent(
	comp: List<IndexedInfluence>,
	allMeshes: List<Mesh>,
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
