/** Persistent homology Max-Tree island mask builder and dual Min-Tree lake filter for PSLG extraction. */
package io.github.psd2live.core.mesh

import kotlin.math.max
import kotlin.math.min

internal fun buildMaxTreeMask(
	roiW: Int,
	roiH: Int,
	roiX: Int,
	roiY: Int,
	workAlpha8: ByteArray,
	workAlpha: DoubleArray?,
	foot: Double,
	noiseFloor: Double,
	noiseFloor8: Int,
	totalMass: Double,
	islandMassRatio: Double,
	finalMask: BooleanArray,
	reefs: ArrayList<Point>,
): Boolean {
	val roiN = roiW * roiH
	val counts = IntArray(256)
	var activeNon255 = 0
	var has255 = false
	for (i in 0 until roiN) {
		val a8 = workAlpha8[i].toInt() and 0xff
		if (a8 == 255) {
			has255 = true
		} else if (a8 > noiseFloor8) {
			counts[a8]++
			activeNon255++
		}
	}
	if (!has255 && activeNon255 == 0) return false

	val parent = IntArray(roiN) { -1 }
	val compArea = IntArray(roiN)
	val compVol = DoubleArray(roiN)
	val compLevel8 = ByteArray(roiN)

	fun find(x0: Int): Int {
		var x = x0
		while (parent[x] != x) x = parent[x]
		var cur = x0
		while (cur != x) {
			val next = parent[cur]
			parent[cur] = x
			cur = next
		}
		return x
	}

	fun flushVol(root: Int, level: Double, level8: Byte) {
		val diff = PslgExtraction.ALPHA_LUT[compLevel8[root].toInt() and 0xff] - level
		if (diff > 0.0) {
			compVol[root] += compArea[root] * diff
			compLevel8[root] = level8
		}
	}

	val roiWMinus1 = roiW - 1
	val roiHMinus1 = roiH - 1
	val opaqueByte = (-1).toByte()

	// Fast scanline pass for fully opaque pixels (a8 == 255):
	// compLevel == 1.0, flushVol is a no-op, saddle-cut never triggers, and contiguous runs share one root.
	if (has255) {
		for (py in 0 until roiH) {
			val row = py * roiW
			var leftRoot = -1
			for (px in 0 until roiW) {
				val p = row + px
				if (workAlpha8[p] != opaqueByte) {
					leftRoot = -1
					continue
				}
				if (leftRoot >= 0) {
					parent[p] = leftRoot
					compArea[leftRoot]++
					if (py > 0 && px < roiWMinus1) {
						val up = p - roiW
						if (workAlpha8[up] != opaqueByte && workAlpha8[up + 1] == opaqueByte) {
							val rq = find(up + 1)
							if (leftRoot != rq) {
								if (compArea[leftRoot] < compArea[rq]) {
									parent[leftRoot] = rq
									compArea[rq] += compArea[leftRoot]
									leftRoot = rq
								} else {
									parent[rq] = leftRoot
									compArea[leftRoot] += compArea[rq]
								}
							}
						}
					}
				} else {
					parent[p] = p
					compArea[p] = 1
					compLevel8[p] = opaqueByte
					var rp = p
					if (py > 0) {
						val up = p - roiW
						if (px > 0 && workAlpha8[up - 1] == opaqueByte) {
							val rq = find(up - 1)
							if (rp != rq) {
								if (compArea[rp] < compArea[rq]) {
									parent[rp] = rq; compArea[rq] += compArea[rp]; rp = rq
								} else {
									parent[rq] = rp; compArea[rp] += compArea[rq]
								}
							}
						}
						if (workAlpha8[up] == opaqueByte) {
							val rq = find(up)
							if (rp != rq) {
								if (compArea[rp] < compArea[rq]) {
									parent[rp] = rq; compArea[rq] += compArea[rp]; rp = rq
								} else {
									parent[rq] = rp; compArea[rp] += compArea[rq]
								}
							}
						}
						if (px < roiWMinus1 && workAlpha8[up + 1] == opaqueByte) {
							val rq = find(up + 1)
							if (rp != rq) {
								if (compArea[rp] < compArea[rq]) {
									parent[rp] = rq; compArea[rq] += compArea[rp]; rp = rq
								} else {
									parent[rq] = rp; compArea[rp] += compArea[rq]
								}
							}
						}
					}
					leftRoot = rp
				}
			}
		}
	}

	val islandThreshold = islandMassRatio * totalMass

	if (activeNon255 > 0) {
		val offsets = IntArray(256)
		for (a8 in 254 downTo 0) offsets[a8] = offsets[a8 + 1] + counts[a8]
		val writePos = IntArray(255) { offsets[it + 1] }
		val sorted = IntArray(activeNon255)
		for (i in 0 until roiN) {
			val a8 = workAlpha8[i].toInt() and 0xff
			if (a8 > noiseFloor8 && a8 < 255) sorted[writePos[a8]++] = i
		}

		val dx8 = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
		val dy8 = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
		val dOff8 = intArrayOf(-roiW - 1, -roiW, -roiW + 1, -1, 1, roiW - 1, roiW, roiW + 1)

		for (a8 in 254 downTo noiseFloor8 + 1) {
			val start = offsets[a8 + 1]
			val end = offsets[a8]
			if (start == end) continue
			val currAlpha = PslgExtraction.ALPHA_LUT[a8]
			val currByte = a8.toByte()
			for (pos in start until end) {
				val p = sorted[pos]
				parent[p] = p
				compArea[p] = 1
				compVol[p] = 0.0
				compLevel8[p] = currByte
				val px = p % roiW; val py = p / roiW
				var rp = p
				val interior = px > 0 && px < roiWMinus1 && py > 0 && py < roiHMinus1
				for (k in 0 until 8) {
					val q: Int
					if (interior) {
						q = p + dOff8[k]
					} else {
						val nx = px + dx8[k]; val ny = py + dy8[k]
						if (nx < 0 || nx >= roiW || ny < 0 || ny >= roiH) continue
						q = ny * roiW + nx
					}
					if (parent[q] < 0) continue
					val rq = find(q)
					if (rp == rq) continue
					flushVol(rp, currAlpha, currByte)
					flushVol(rq, currAlpha, currByte)
					// Saddle-cut rule (Spec 3.1.1): two valid islands meeting below featherFoot stay separate.
					if (currAlpha < foot && compVol[rp] >= islandThreshold && compVol[rq] >= islandThreshold) {
						continue
					}
					if (compArea[rp] < compArea[rq]) {
						parent[rp] = rq
						compArea[rq] += compArea[rp]
						compVol[rq] += compVol[rp]
						compLevel8[rq] = currByte
						rp = rq
					} else {
						parent[rq] = rp
						compArea[rp] += compArea[rq]
						compVol[rp] += compVol[rq]
						compLevel8[rp] = currByte
					}
				}
			}
		}
	}

	// Flush all surviving roots down to noiseFloor and select valid islands vs offshore reefs.
	val survivingRoot = BooleanArray(roiN)
	val reefTrackFloor = islandThreshold * 0.1
	var anySurviving = false
	var bestRoot = -1
	var bestVol = -1.0
	val candidateReefRoots = ArrayList<Int>(4)
	val noiseFloorByte = noiseFloor8.toByte()
	for (i in 0 until roiN) {
		if (parent[i] == i) {
			flushVol(i, noiseFloor, noiseFloorByte)
			val vol = compVol[i]
			if (vol > bestVol) { bestVol = vol; bestRoot = i }
			if (vol >= islandThreshold) {
				survivingRoot[i] = true
				anySurviving = true
			} else if (vol >= reefTrackFloor) {
				candidateReefRoots += i
			}
		}
	}
	if (!anySurviving) {
		if (bestRoot >= 0 && bestVol > 0.0) survivingRoot[bestRoot] = true else return false
	}

	val reefSlotByRoot = if (candidateReefRoots.isEmpty()) null else HashMap<Int, Int>(candidateReefRoots.size * 2).also { map ->
		var slot = 0
		for (r in candidateReefRoots) if (!survivingRoot[r]) map[r] = slot++
	}.takeIf { it.isNotEmpty() }
	val reefSumX = if (reefSlotByRoot != null) DoubleArray(reefSlotByRoot.size) else null
	val reefSumY = if (reefSlotByRoot != null) DoubleArray(reefSlotByRoot.size) else null
	val reefCount = if (reefSlotByRoot != null) IntArray(reefSlotByRoot.size) else null

	var anyFoot = false
	for (i in 0 until roiN) {
		if (parent[i] < 0) continue
		val a = if (workAlpha != null) workAlpha[i] else PslgExtraction.ALPHA_LUT[workAlpha8[i].toInt() and 0xff]
		if (a <= foot) continue
		val r = find(i)
		if (survivingRoot[r]) {
			finalMask[i] = true
			anyFoot = true
		} else if (reefSlotByRoot != null) {
			val slot = reefSlotByRoot[r]
			if (slot != null) {
				reefSumX!![slot] += roiX + (i % roiW) + 0.5
				reefSumY!![slot] += roiY + (i / roiW) + 0.5
				reefCount!![slot]++
			}
		}
	}
	if (!anyFoot) return false
	if (reefSlotByRoot != null) {
		for (r in candidateReefRoots) {
			if (survivingRoot[r]) continue
			val slot = reefSlotByRoot[r] ?: continue
			val cnt = reefCount!![slot]
			if (cnt > 0) reefs += Point(reefSumX!![slot] / cnt, reefSumY!![slot] / cnt)
		}
	}
	return true
}

/**
 * Exact 4-connected dual Min-Tree over (1 - alpha) (ascending alpha sweep) to compute each internal
 * cavity's persistent hole volume integral ∫[α_min .. α_rim] Area(h_α) dα / M_total (Spec Section 3.1.3).
 */
internal fun filterHolesMinTree(
	w: Int,
	h: Int,
	finalMask: BooleanArray,
	alpha: DoubleArray?,
	alpha8: ByteArray,
	foot: Double,
	foot8: Int,
	totalMass: Double,
	lakeVolumeRatio: Double,
) {
	val n = w * h
	val wMinus1 = w - 1
	val hMinus1 = h - 1

	// 1a) Fast horizontal-span scanline flood-fill of the exterior sea (1 byte/px, zero div/mod).
	val sea = BooleanArray(n)
	var spanY = IntArray(min(max(256, h * 4), n))
	var spanX = IntArray(spanY.size)
	var spanTop = 0
	fun pushSpan(y: Int, x: Int) {
		if (spanTop >= spanY.size) {
			val next = spanY.size shl 1
			spanY = spanY.copyOf(next)
			spanX = spanX.copyOf(next)
		}
		spanY[spanTop] = y
		spanX[spanTop] = x
		spanTop++
	}
	fun seedBorder(y: Int, x: Int) {
		val p = y * w + x
		if (!finalMask[p] && !sea[p]) {
			sea[p] = true
			pushSpan(y, x)
		}
	}
	for (x in 0 until w) {
		seedBorder(0, x)
		if (hMinus1 > 0) seedBorder(hMinus1, x)
	}
	for (y in 1 until hMinus1) {
		seedBorder(y, 0)
		if (wMinus1 > 0) seedBorder(y, wMinus1)
	}
	while (spanTop > 0) {
		val cy = spanY[--spanTop]
		val sx = spanX[spanTop]
		val row = cy * w
		var xl = sx
		while (xl > 0) {
			val q = row + xl - 1
			if (finalMask[q] || sea[q]) break
			sea[q] = true
			xl--
		}
		var xr = sx
		while (xr < wMinus1) {
			val q = row + xr + 1
			if (finalMask[q] || sea[q]) break
			sea[q] = true
			xr++
		}
		if (cy > 0) {
			val ny = cy - 1
			val nRow = ny * w
			var inRun = false
			for (x in xl..xr) {
				val q = nRow + x
				if (!finalMask[q] && !sea[q]) {
					if (!inRun) {
						sea[q] = true
						pushSpan(ny, x)
						inRun = true
					}
				} else {
					inRun = false
				}
			}
		}
		if (cy < hMinus1) {
			val ny = cy + 1
			val nRow = ny * w
			var inRun = false
			for (x in xl..xr) {
				val q = nRow + x
				if (!finalMask[q] && !sea[q]) {
					if (!inRun) {
						sea[q] = true
						pushSpan(ny, x)
						inRun = true
					}
				} else {
					inRun = false
				}
			}
		}
	}

	// Fast exit: most layers have no interior holes at all (skip compOf, stack, and Min-Tree completely).
	var firstInterior = -1
	for (i in 0 until n) {
		if (!finalMask[i] && !sea[i]) {
			firstInterior = i
			break
		}
	}
	if (firstInterior < 0) return

	// 1b) Collect 4-connected interior hole components only.
	val compOf = IntArray(n) { -1 }
	var dfsCap = 1024
	var dfsStack = IntArray(dfsCap)
	var compCap = 16
	var compStart = IntArray(compCap)
	var compEnd = IntArray(compCap)
	var compMinAlpha = DoubleArray(compCap)
	var holeCount = 0
	var pool = IntArray(min(n, 4096))
	var poolLen = 0

	for (start in firstInterior until n) {
		if (finalMask[start] || sea[start] || compOf[start] >= 0) continue
		val id = holeCount++
		if (id >= compCap) {
			compCap = compCap shl 1
			compStart = compStart.copyOf(compCap)
			compEnd = compEnd.copyOf(compCap)
			compMinAlpha = compMinAlpha.copyOf(compCap)
		}
		var top = 0
		dfsStack[top++] = start
		compOf[start] = id
		val startPool = poolLen
		var minA = 1.0
		while (top > 0) {
			val p = dfsStack[--top]
			if (poolLen >= pool.size) pool = pool.copyOf(min(n, pool.size shl 1))
			pool[poolLen++] = p
			val a = if (alpha != null) alpha[p] else PslgExtraction.ALPHA_LUT[alpha8[p].toInt() and 0xff]
			if (a < minA) minA = a
			val px = p % w; val py = p / w
			if (px < wMinus1) {
				val q = p + 1
				if (!finalMask[q] && !sea[q] && compOf[q] < 0) {
					compOf[q] = id
					if (top >= dfsCap) { dfsCap = dfsCap shl 1; dfsStack = dfsStack.copyOf(dfsCap) }
					dfsStack[top++] = q
				}
			}
			if (px > 0) {
				val q = p - 1
				if (!finalMask[q] && !sea[q] && compOf[q] < 0) {
					compOf[q] = id
					if (top >= dfsCap) { dfsCap = dfsCap shl 1; dfsStack = dfsStack.copyOf(dfsCap) }
					dfsStack[top++] = q
				}
			}
			if (py < hMinus1) {
				val q = p + w
				if (!finalMask[q] && !sea[q] && compOf[q] < 0) {
					compOf[q] = id
					if (top >= dfsCap) { dfsCap = dfsCap shl 1; dfsStack = dfsStack.copyOf(dfsCap) }
					dfsStack[top++] = q
				}
			}
			if (py > 0) {
				val q = p - w
				if (!finalMask[q] && !sea[q] && compOf[q] < 0) {
					compOf[q] = id
					if (top >= dfsCap) { dfsCap = dfsCap shl 1; dfsStack = dfsStack.copyOf(dfsCap) }
					dfsStack[top++] = q
				}
			}
		}
		compStart[id] = startPool
		compEnd[id] = poolLen
		compMinAlpha[id] = minA
	}
	if (holeCount == 0) return

	// 2) Ascending 256-bucket Min-Tree over all ROI pixels.
	val counts = IntArray(256)
	val level8 = ByteArray(n)
	for (i in 0 until n) {
		val a8 = alpha8[i].toInt() and 0xff
		val lv = if (finalMask[i]) a8 else min(a8, foot8)
		level8[i] = lv.toByte()
		counts[lv]++
	}
	val offsets = IntArray(257)
	for (a8 in 0..255) offsets[a8 + 1] = offsets[a8] + counts[a8]
	val writePos = IntArray(256) { offsets[it] }
	val sorted = IntArray(n)
	for (i in 0 until n) sorted[writePos[level8[i].toInt() and 0xff]++] = i

	val parent = IntArray(n) { -1 }
	val area = IntArray(n)
	val volume = DoubleArray(n)
	val lastLevel8 = ByteArray(n)
	val touchesSea = BooleanArray(n)
	val repHole = IntArray(n) { -1 }
	val holePersistentVol = DoubleArray(holeCount)
	val holeSettled = BooleanArray(holeCount)
	val hx = intArrayOf(1, -1, 0, 0)
	val hy = intArrayOf(0, 0, 1, -1)

	fun find(x0: Int): Int {
		var x = x0
		while (parent[x] != x) x = parent[x]
		var cur = x0
		while (cur != x) {
			val next = parent[cur]
			parent[cur] = x
			cur = next
		}
		return x
	}

	fun flush(root: Int, curr: Double, currByte: Byte) {
		val diff = curr - PslgExtraction.ALPHA_LUT[lastLevel8[root].toInt() and 0xff]
		if (diff > 0.0) {
			volume[root] += area[root] * diff
			lastLevel8[root] = currByte
		}
	}

	for (a8 in 0..255) {
		val start = offsets[a8]
		val end = offsets[a8 + 1]
		if (start == end) continue
		val currAlpha = PslgExtraction.ALPHA_LUT[a8]
		val currByte = a8.toByte()
		for (pos in start until end) {
			val p = sorted[pos]
			parent[p] = p
			area[p] = 1
			volume[p] = 0.0
			lastLevel8[p] = currByte
			val cid = compOf[p]
			val px = p % w; val py = p / w
			val border = px == 0 || py == 0 || px == wMinus1 || py == hMinus1
			touchesSea[p] = border || sea[p]
			repHole[p] = cid

			var rp = p
			for (k in 0..3) {
				val nx = px + hx[k]; val ny = py + hy[k]
				if (nx !in 0 until w || ny !in 0 until h) continue
				val q = ny * w + nx
				if (parent[q] < 0) continue
				val rq = find(q)
				if (rp == rq) continue
				flush(rp, currAlpha, currByte)
				flush(rq, currAlpha, currByte)

				val seaP = touchesSea[rp]; val seaQ = touchesSea[rq]
				if (seaP != seaQ) {
					val seaRoot = if (seaP) rp else rq
					val holeRoot = if (seaP) rq else rp
					val hid = repHole[holeRoot]
					if (hid >= 0 && !holeSettled[hid]) {
						holePersistentVol[hid] = volume[holeRoot]
						holeSettled[hid] = true
					}
					parent[holeRoot] = seaRoot
					area[seaRoot] += area[holeRoot]
					touchesSea[seaRoot] = true
					rp = seaRoot
				} else if (seaP) {
					if (area[rp] < area[rq]) {
						parent[rp] = rq; area[rq] += area[rp]; rp = rq
					} else {
						parent[rq] = rp; area[rp] += area[rq]
					}
				} else {
					// Two interior cavities meet at an internal saddle (Elder Rule: deeper/larger absorbs).
					val keepP = when {
						repHole[rp] >= 0 && repHole[rq] < 0 -> true
						repHole[rp] < 0 && repHole[rq] >= 0 -> false
						else -> volume[rp] >= volume[rq]
					}
					val big = if (keepP) rp else rq
					val small = if (keepP) rq else rp
					val smallHid = repHole[small]
					if (smallHid >= 0 && smallHid != repHole[big] && !holeSettled[smallHid]) {
						holePersistentVol[smallHid] = volume[small]
						holeSettled[smallHid] = true
					}
					parent[small] = big
					area[big] += area[small]
					volume[big] += volume[small]
					lastLevel8[big] = currByte
					rp = big
				}
			}
		}
	}

	val lakeThreshold = lakeVolumeRatio * totalMass
	for (hid in 0 until holeCount) {
		val keep = compMinAlpha[hid] < foot && holePersistentVol[hid] >= lakeThreshold
		if (!keep) {
			for (i in compStart[hid] until compEnd[hid]) finalMask[pool[i]] = true
		}
	}
}
