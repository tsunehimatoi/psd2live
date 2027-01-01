/** Symbolic expression algebra and pairwise seam unwinding solver for Cubism compatibility. */
package io.github.psd2live.targets.cubism.compat

import kotlin.math.abs

internal sealed interface OriginRef {
	data class MeshVertex(val meshId: String, val vertex: Int) : OriginRef
	data class External(val groupKey: String, val vertex: Int) : OriginRef
}

internal data class SymTerm(
	val origin: OriginRef,
	val channels: List<Int>,
)

internal data class UnwoundPair(
	val wA: Float,
	val wB: Float,
	val preA: MutableMap<SymTerm, Float>,
	val preB: MutableMap<SymTerm, Float>,
)

internal fun unwindPair(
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

internal fun unwindDynamicPair(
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

// ---- Symbolic Expression Algebra Helpers ----

internal fun addTerm(map: MutableMap<SymTerm, Float>, key: SymTerm, delta: Float) {
	if (abs(delta) < WEIGHT_EPS) return
	val next = (map[key] ?: 0f) + delta
	if (abs(next) < WEIGHT_EPS) map.remove(key) else map[key] = next
}

internal fun applySymbolicSeamStep(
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

internal fun subtractExpr(a: Map<SymTerm, Float>, b: Map<SymTerm, Float>): MutableMap<SymTerm, Float> {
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

internal fun maxExprError(a: Map<SymTerm, Float>, b: Map<SymTerm, Float>): Float {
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

internal fun solveScalarRatio(num: Map<SymTerm, Float>, den: Map<SymTerm, Float>): Float? {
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

internal fun maxChannelDegree(expr: Map<SymTerm, Float>, chId: Int): Int {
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
