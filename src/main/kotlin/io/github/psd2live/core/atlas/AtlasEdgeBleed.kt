package io.github.psd2live.core.atlas

import kotlin.math.max
import kotlin.math.min

/**
 * `O(perimeter * passes)` synchronous multi-source BFS frontier alpha-aware edge color extrusion (bleed).
 *
 * Propagates average RGB from opaque pixels (`alpha > 0`) outward for [passes] rings into transparent pixels
 * (`alpha == 0`) while keeping `alpha == 0`, eliminating dark/bright AA halo fringes under GPU bilinear/mipmap
 * downsampling without scanning interior opaque pixels repeatedly.
 */
internal object AtlasEdgeBleed {
	fun bleedTransparentRing(
		rgba: ByteArray,
		written: BooleanArray,
		w: Int,
		h: Int,
		passes: Int,
		checkCancelled: () -> Unit = {},
	) {
		val total = w * h
		if (total == 0 || passes <= 0) return
		// state: 0 = unvisited transparent, 1 = valid color source, 2 = queued in current frontier wave
		val state = ByteArray(total)
		var opaqueCount = 0
		for (i in 0 until total) {
			if (written[i] && (rgba[i * 4 + 3].toInt() and 0xFF) > 0) {
				state[i] = 1
				opaqueCount++
			}
		}
		if (opaqueCount == 0 || opaqueCount == total) return

		var frontier = IntArray(min(total, max(64, (w + h) * 4)))
		var frontierSize = seedInitialFrontier(state, w, h, opaqueCount * 2 <= total) { pos, idx ->
			if (frontier.size == pos) frontier = frontier.copyOf(frontier.size * 2)
			frontier[pos] = idx
		}

		var nextFrontier = IntArray(max(64, frontierSize))
		var waveRgb = IntArray(max(64, frontierSize))

		for (pass in 0 until passes) {
			checkAtlasCancelled(checkCancelled)
			if (frontierSize == 0) break
			if (waveRgb.size < frontierSize) waveRgb = IntArray(frontierSize)

			for (k in 0 until frontierSize) {
				val idx = frontier[k]
				val y = idx / w
				val x = idx - y * w
				val ny0 = if (y > 0) y - 1 else 0
				val ny1 = if (y + 1 < h) y + 1 else h - 1
				val nx0 = if (x > 0) x - 1 else 0
				val nx1 = if (x + 1 < w) x + 1 else w - 1
				var sr = 0; var sg = 0; var sb = 0; var cnt = 0
				for (ny in ny0..ny1) {
					val nRow = ny * w
					for (nx in nx0..nx1) {
						val nIdx = nRow + nx
						if (state[nIdx].toInt() != 1) continue
						val no = nIdx * 4
						sr += rgba[no].toInt() and 0xFF
						sg += rgba[no + 1].toInt() and 0xFF
						sb += rgba[no + 2].toInt() and 0xFF
						cnt++
					}
				}
				waveRgb[k] = if (cnt > 0) ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt) else 0
			}

			for (k in 0 until frontierSize) {
				val idx = frontier[k]
				val rgb = waveRgb[k]
				val o = idx * 4
				rgba[o] = ((rgb ushr 16) and 0xFF).toByte()
				rgba[o + 1] = ((rgb ushr 8) and 0xFF).toByte()
				rgba[o + 2] = (rgb and 0xFF).toByte()
				rgba[o + 3] = 0
				written[idx] = true
				state[idx] = 1
			}

			var nextSize = 0
			if (pass + 1 < passes) {
				for (k in 0 until frontierSize) {
					val idx = frontier[k]
					val y = idx / w
					val x = idx - y * w
					val ny0 = if (y > 0) y - 1 else 0
					val ny1 = if (y + 1 < h) y + 1 else h - 1
					val nx0 = if (x > 0) x - 1 else 0
					val nx1 = if (x + 1 < w) x + 1 else w - 1
					for (ny in ny0..ny1) {
						val nRow = ny * w
						for (nx in nx0..nx1) {
							val nIdx = nRow + nx
							if (state[nIdx].toInt() == 0) {
								state[nIdx] = 2
								if (nextSize == nextFrontier.size) nextFrontier = nextFrontier.copyOf(nextFrontier.size * 2)
								nextFrontier[nextSize++] = nIdx
							}
						}
					}
				}
			}
			val tmp = frontier; frontier = nextFrontier; nextFrontier = tmp
			frontierSize = nextSize
		}
	}

	/**
	 * `O(perimeter * passes)` BFS frontier ARGB page edge-color extrusion.
	 * Writes averaged neighbor RGB (with `alpha == 0`) ONLY into pixels where `data[idx] == 0`.
	 */
	fun bleedArgbPageTile(
		data: IntArray,
		pageWidth: Int,
		pageHeight: Int,
		x0: Int,
		y0: Int,
		x1: Int,
		y1: Int,
		passes: Int,
	) {
		if (passes <= 0 || pageWidth <= 0 || pageHeight <= 0) return
		val tx0 = x0.coerceIn(0, pageWidth)
		val ty0 = y0.coerceIn(0, pageHeight)
		val tx1 = x1.coerceIn(tx0, pageWidth)
		val ty1 = y1.coerceIn(ty0, pageHeight)
		if (tx1 <= tx0 || ty1 <= ty0) return

		val wx0 = (tx0 - passes).coerceAtLeast(0)
		val wy0 = (ty0 - passes).coerceAtLeast(0)
		val wx1 = (tx1 + passes).coerceAtMost(pageWidth)
		val wy1 = (ty1 + passes).coerceAtMost(pageHeight)
		val w = wx1 - wx0
		val h = wy1 - wy0
		val total = w * h
		if (total <= 0) return

		// state: 0 = eligible empty (data == 0), 1 = valid color source, 2 = queued in wave, 3 = blocked non-zero pixel
		val state = ByteArray(total)
		var seedCount = 0
		var emptyCount = 0
		for (ly in 0 until h) {
			val py = wy0 + ly
			val inY = py in ty0 until ty1
			val pRow = py * pageWidth
			val lRow = ly * w
			for (lx in 0 until w) {
				val px = wx0 + lx
				val argb = data[pRow + px]
				val idx = lRow + lx
				if (inY && px in tx0 until tx1 && (argb ushr 24) != 0) {
					state[idx] = 1
					seedCount++
				} else if (argb == 0) {
					emptyCount++
				} else {
					state[idx] = 3
				}
			}
		}
		if (seedCount == 0 || emptyCount == 0) return

		var frontier = IntArray(min(total, max(64, (w + h) * 4)))
		var frontierSize = seedInitialFrontier(state, w, h, seedCount <= emptyCount) { pos, idx ->
			if (frontier.size == pos) frontier = frontier.copyOf(frontier.size * 2)
			frontier[pos] = idx
		}

		var nextFrontier = IntArray(max(64, frontierSize))
		var waveRgb = IntArray(max(64, frontierSize))

		for (pass in 0 until passes) {
			if (Thread.currentThread().isInterrupted) return
			if (frontierSize == 0) break
			if (waveRgb.size < frontierSize) waveRgb = IntArray(frontierSize)

			for (k in 0 until frontierSize) {
				val idx = frontier[k]
				val ly = idx / w
				val lx = idx - ly * w
				val ny0 = if (ly > 0) ly - 1 else 0
				val ny1 = if (ly + 1 < h) ly + 1 else h - 1
				val nx0 = if (lx > 0) lx - 1 else 0
				val nx1 = if (lx + 1 < w) lx + 1 else w - 1
				var sr = 0; var sg = 0; var sb = 0; var cnt = 0
				for (ny in ny0..ny1) {
					val nRow = ny * w
					val pRow = (wy0 + ny) * pageWidth + wx0
					for (nx in nx0..nx1) {
						if (state[nRow + nx].toInt() != 1) continue
						val c = data[pRow + nx]
						sr += (c ushr 16) and 0xFF
						sg += (c ushr 8) and 0xFF
						sb += c and 0xFF
						cnt++
					}
				}
				waveRgb[k] = if (cnt > 0) ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt) else 0
			}

			for (k in 0 until frontierSize) {
				val idx = frontier[k]
				val ly = idx / w
				val lx = idx - ly * w
				data[(wy0 + ly) * pageWidth + (wx0 + lx)] = waveRgb[k] // alpha == 0
				state[idx] = 1
			}

			var nextSize = 0
			if (pass + 1 < passes) {
				for (k in 0 until frontierSize) {
					val idx = frontier[k]
					val ly = idx / w
					val lx = idx - ly * w
					val ny0 = if (ly > 0) ly - 1 else 0
					val ny1 = if (ly + 1 < h) ly + 1 else h - 1
					val nx0 = if (lx > 0) lx - 1 else 0
					val nx1 = if (lx + 1 < w) lx + 1 else w - 1
					for (ny in ny0..ny1) {
						val nRow = ny * w
						for (nx in nx0..nx1) {
							val nIdx = nRow + nx
							if (state[nIdx].toInt() == 0) {
								state[nIdx] = 2
								if (nextSize == nextFrontier.size) nextFrontier = nextFrontier.copyOf(nextFrontier.size * 2)
								nextFrontier[nextSize++] = nIdx
							}
						}
					}
				}
			}
			val tmp = frontier; frontier = nextFrontier; nextFrontier = tmp
			frontierSize = nextSize
		}
	}

	private inline fun seedInitialFrontier(
		state: ByteArray,
		w: Int,
		h: Int,
		scanSeeds: Boolean,
		emit: (size: Int, idx: Int) -> Unit,
	): Int {
		var count = 0
		if (scanSeeds) {
			for (y in 0 until h) {
				val row = y * w
				val ny0 = if (y > 0) y - 1 else 0
				val ny1 = if (y + 1 < h) y + 1 else h - 1
				for (x in 0 until w) {
					if (state[row + x].toInt() != 1) continue
					val nx0 = if (x > 0) x - 1 else 0
					val nx1 = if (x + 1 < w) x + 1 else w - 1
					for (ny in ny0..ny1) {
						val nRow = ny * w
						for (nx in nx0..nx1) {
							val nIdx = nRow + nx
							if (state[nIdx].toInt() == 0) {
								state[nIdx] = 2
								emit(count, nIdx)
								count++
							}
						}
					}
				}
			}
		} else {
			for (y in 0 until h) {
				val row = y * w
				val ny0 = if (y > 0) y - 1 else 0
				val ny1 = if (y + 1 < h) y + 1 else h - 1
				for (x in 0 until w) {
					val idx = row + x
					if (state[idx].toInt() != 0) continue
					val nx0 = if (x > 0) x - 1 else 0
					val nx1 = if (x + 1 < w) x + 1 else w - 1
					var touchesSeed = false
					outer@ for (ny in ny0..ny1) {
						val nRow = ny * w
						for (nx in nx0..nx1) {
							if (state[nRow + nx].toInt() == 1) {
								touchesSeed = true
								break@outer
							}
						}
					}
					if (touchesSeed) {
						state[idx] = 2
						emit(count, idx)
						count++
					}
				}
			}
		}
		return count
	}
}
