package io.github.psd2live.core.atlas

import kotlin.math.max
import kotlin.math.min

/** Checks both explicit cancel callback and thread interruption throughout atlas solving and baking. */
internal fun checkAtlasCancelled(checkCancelled: () -> Unit) {
	checkCancelled()
	if (Thread.currentThread().isInterrupted) {
		throw InterruptedException("Atlas operation cancelled")
	}
}

/**
 * Dual-Level Bitmask Pyramid for one atlas page:
 * - L2 Fine Grid: `LongArray(rows * wordsPerRow)` (128 KB for 1024×1024 — fits in L2 cache).
 * - L1 `8×8` Dual Coarse Pyramid: `coarseAny` (any cell set) + `coarseFull` (all 64 cells set) (2 KB — fits in L1 cache).
 *
 * Supports negative / out-of-bounds coordinates safely in [stamp] and [collidesClipped] so edge-placed
 * `MANUAL` islands (e.g. `x = 0` with `safetyMarginPx > 0`) stamp accurately without unsigned-shift corruption.
 */
internal class PageBitmaskGrid(val cols: Int, val rows: Int) {
	private val wordsPerRow = (cols + 63) ushr 6
	private val lastWordMask: Long = if ((cols and 63) == 0) -1L else (1L shl (cols and 63)) - 1L
	private val fine = LongArray(rows * wordsPerRow)

	private val coarseCols = (cols + 7) ushr 3
	private val coarseRows = (rows + 7) ushr 3
	private val coarseWordsPerRow = (coarseCols + 63) ushr 6
	private val coarseAny = LongArray(coarseRows * coarseWordsPerRow)
	private val coarseFull = LongArray(coarseRows * coarseWordsPerRow)
	private val rowFirstFree = IntArray(rows)
	private var firstNonFullRow = 0

	fun collides(mask: IslandMask, cx: Int, cy: Int): Boolean {
		if (cx < 0 || cy < 0 || cx + mask.maskCellsW > cols || cy + mask.maskCellsH > rows) return true
		return blockedShifts(mask, cx, cy) > 0
	}

	/**
	 * How many positions from `(cx, cy)` rightward are certain to collide, or `0` when [mask] fits there. [mask] must lie
	 * inside the page at `(cx, cy)`.
	 *
	 * An occupied page cell under the last of `n` consecutive cells of a mask row stays covered while the mask moves right
	 * by up to `n - 1`, so none of those positions needs a check of its own.
	 */
	private fun blockedShifts(mask: IslandMask, cx: Int, cy: Int): Int {
		// L1 coarseAny fast-accept: if every overlapping 8x8 superblock is completely empty, zero collision!
		val bx0 = cx ushr 3
		val bx1 = (cx + mask.maskCellsW - 1) ushr 3
		val by0 = cy ushr 3
		val by1 = (cy + mask.maskCellsH - 1) ushr 3
		var anyOccupiedBlock = false
		blockLoop@ for (by in by0..by1) {
			val cOff = by * coarseWordsPerRow
			var bx = bx0
			while (bx <= bx1) {
				val wIdx = bx ushr 6
				val bitStart = bx and 63
				val endInWord = min(63, bitStart + (bx1 - bx))
				val spanBits = endInWord - bitStart + 1
				val bitMask = if (spanBits >= 64) -1L else ((1L shl spanBits) - 1L) shl bitStart
				if ((coarseAny[cOff + wIdx] and bitMask) != 0L) {
					anyOccupiedBlock = true
					break@blockLoop
				}
				bx += spanBits
			}
		}
		if (!anyOccupiedBlock) return 0

		// L2 fine word-shifted bitmask intersection (64 cells tested per CPU instruction).
		val wordShift = cx ushr 6
		val bitShift = cx and 63
		val invShift = 64 - bitShift
		val mwpr = mask.wordsPerRow
		val mWords = mask.words

		for (my in mask.checkOrder) {
			val pRowOff = (cy + my) * wordsPerRow + wordShift
			val mRowOff = my * mwpr
			for (w in 0 until mwpr) {
				val mw = mWords[mRowOff + w]
				if (mw == 0L) continue
				var page = fine[pRowOff + w] ushr bitShift
				if (bitShift != 0 && wordShift + w + 1 < wordsPerRow) page = page or (fine[pRowOff + w + 1] shl invShift)
				val hit = mw and page
				if (hit == 0L) continue
				// Length of the run of set mask cells ending at the rightmost collision in this word.
				return java.lang.Long.numberOfLeadingZeros((mw shl java.lang.Long.numberOfLeadingZeros(hit)).inv())
			}
		}
		return 0
	}

	/**
	 * Like [collides], but treats probe cells outside `[0, cols) × [0, rows)` as non-colliding so a dilated
	 * safety-margin probe (or edge-placed `MANUAL` island) can touch page borders cleanly.
	 */
	fun collidesClipped(mask: IslandMask, cx: Int, cy: Int): Boolean {
		if (cx >= 0 && cy >= 0 && cx + mask.maskCellsW <= cols && cy + mask.maskCellsH <= rows) {
			return collides(mask, cx, cy)
		}
		// Clipped L1 coarseAny fast-accept over the in-bounds region.
		val x0 = max(0, cx)
		val x1 = min(cols - 1, cx + mask.maskCellsW - 1)
		val y0 = max(0, cy)
		val y1 = min(rows - 1, cy + mask.maskCellsH - 1)
		if (x0 > x1 || y0 > y1) return false

		val bx0 = x0 ushr 3
		val bx1 = x1 ushr 3
		val by0 = y0 ushr 3
		val by1 = y1 ushr 3
		var anyOccupiedBlock = false
		blockLoop@ for (by in by0..by1) {
			val cOff = by * coarseWordsPerRow
			var bx = bx0
			while (bx <= bx1) {
				val wIdx = bx ushr 6
				val bitStart = bx and 63
				val endInWord = min(63, bitStart + (bx1 - bx))
				val spanBits = endInWord - bitStart + 1
				val bitMask = if (spanBits >= 64) -1L else ((1L shl spanBits) - 1L) shl bitStart
				if ((coarseAny[cOff + wIdx] and bitMask) != 0L) {
					anyOccupiedBlock = true
					break@blockLoop
				}
				bx += spanBits
			}
		}
		if (!anyOccupiedBlock) return false

		val mwpr = mask.wordsPerRow
		val mWords = mask.words
		for (my in mask.checkOrder) {
			val py = cy + my
			if (py !in 0 until rows) continue
			val pRowOff = py * wordsPerRow
			val mRowOff = my * mwpr
			for (w in 0 until mwpr) {
				val mw = mWords[mRowOff + w]
				if (mw == 0L) continue
				val bitStart = cx + (w shl 6)
				if (bitStart >= cols || bitStart + 64 <= 0) continue
				if (bitStart >= 0) {
					val pWordIdx = bitStart ushr 6
					val bShift = bitStart and 63
					if (((mw shl bShift) and fine[pRowOff + pWordIdx]) != 0L) return true
					if (bShift != 0 && pWordIdx + 1 < wordsPerRow &&
						((mw ushr (64 - bShift)) and fine[pRowOff + pWordIdx + 1]) != 0L
					) return true
				} else {
					val shiftRight = -bitStart
					if (((mw ushr shiftRight) and fine[pRowOff]) != 0L) return true
				}
			}
		}
		return false
	}

	/**
	 * Stamps [mask] at `(cx, cy)`, clipping cleanly to `[0, cols) × [0, rows)` when `cx < 0`, `cy < 0`,
	 * or the mask extends beyond the right/bottom page edge.
	 */
	fun stamp(mask: IslandMask, cx: Int, cy: Int) {
		val x0 = max(0, cx)
		val x1 = min(cols - 1, cx + mask.maskCellsW - 1)
		val y0 = max(0, cy)
		val y1 = min(rows - 1, cy + mask.maskCellsH - 1)
		if (x0 > x1 || y0 > y1) return

		val mwpr = mask.wordsPerRow
		val mWords = mask.words
		val lastWordIdx = wordsPerRow - 1

		if (cx >= 0 && cx + mask.maskCellsW <= cols) {
			// Common in-bounds fast path.
			val wordShift = cx ushr 6
			val bitShift = cx and 63
			val invShift = 64 - bitShift
			for (my in (y0 - cy)..(y1 - cy)) {
				val py = cy + my
				val pRowOff = py * wordsPerRow
				val mRowOff = my * mwpr
				for (w in 0 until mwpr) {
					val mw = mWords[mRowOff + w]
					if (mw == 0L) continue
					val dstW = wordShift + w
					fine[pRowOff + dstW] = fine[pRowOff + dstW] or (mw shl bitShift)
					if (bitShift != 0 && dstW + 1 < wordsPerRow) {
						fine[pRowOff + dstW + 1] = fine[pRowOff + dstW + 1] or (mw ushr invShift)
					}
				}
				if (lastWordMask != -1L) fine[pRowOff + lastWordIdx] = fine[pRowOff + lastWordIdx] and lastWordMask
				advanceRowFirstFree(py, pRowOff)
			}
		} else {
			// Signed-safe clipped path for negative cx (e.g. MANUAL edge-placed island at x = 0 with margin > 0)
			// or masks overflowing the right page border.
			for (my in (y0 - cy)..(y1 - cy)) {
				val py = cy + my
				val pRowOff = py * wordsPerRow
				val mRowOff = my * mwpr
				for (w in 0 until mwpr) {
					val mw = mWords[mRowOff + w]
					if (mw == 0L) continue
					val bitStart = cx + (w shl 6)
					if (bitStart >= cols || bitStart + 64 <= 0) continue
					if (bitStart >= 0) {
						val dstW = bitStart ushr 6
						val bShift = bitStart and 63
						fine[pRowOff + dstW] = fine[pRowOff + dstW] or (mw shl bShift)
						if (bShift != 0 && dstW + 1 < wordsPerRow) {
							fine[pRowOff + dstW + 1] = fine[pRowOff + dstW + 1] or (mw ushr (64 - bShift))
						}
					} else {
						val shiftRight = -bitStart
						fine[pRowOff] = fine[pRowOff] or (mw ushr shiftRight)
					}
				}
				if (lastWordMask != -1L) fine[pRowOff + lastWordIdx] = fine[pRowOff + lastWordIdx] and lastWordMask
				advanceRowFirstFree(py, pRowOff)
			}
		}

		while (firstNonFullRow < rows && rowFirstFree[firstNonFullRow] >= cols) {
			firstNonFullRow++
		}

		// Update L1 8x8 coarseAny & coarseFull strictly over the clipped in-bounds superblocks.
		val bx0 = x0 ushr 3
		val bx1 = x1 ushr 3
		val by0 = y0 ushr 3
		val by1 = y1 ushr 3
		for (by in by0..by1) {
			val yStart = by shl 3
			val yEnd = min(rows, yStart + 8)
			val cRowOff = by * coarseWordsPerRow
			for (bx in bx0..bx1) {
				val xStart = bx shl 3
				val wIdx = xStart ushr 6
				val bOff = xStart and 63
				val byteMask = 0xFFL shl bOff
				var anySet = false
				var allSet = (yEnd - yStart == 8) && (xStart + 8 <= cols)
				for (y in yStart until yEnd) {
					val bits = fine[y * wordsPerRow + wIdx] and byteMask
					if (bits != 0L) anySet = true
					if (bits != byteMask) allSet = false
				}
				val cwIdx = cRowOff + (bx ushr 6)
				val cBit = 1L shl (bx and 63)
				if (anySet) coarseAny[cwIdx] = coarseAny[cwIdx] or cBit
				if (allSet) coarseFull[cwIdx] = coarseFull[cwIdx] or cBit
			}
		}
	}

	private fun advanceRowFirstFree(py: Int, pRowOff: Int) {
		var ff = rowFirstFree[py]
		while (ff < cols) {
			val word = fine[pRowOff + (ff ushr 6)]
			val shifted = word ushr (ff and 63)
			val inv = shifted.inv()
			if (inv == 0L) {
				ff = (ff or 63) + 1
			} else {
				ff += java.lang.Long.numberOfTrailingZeros(inv)
				break
			}
		}
		rowFirstFree[py] = min(ff, cols)
	}

	/**
	 * Finds the top-leftmost free `(cx, cy)` for [mask] (packed as `(cx shl 16) or cy`), or null if none fits.
	 * Uses `rowFirstFree`, `coarseFull` 8-cell superblock skipping, L2 word-level free-gap skipping, and [blockedShifts].
	 */
	fun findFirstFree(mask: IslandMask): Int? =
		findFirstFreeInRegion(mask, 0, cols - mask.maskCellsW, 0, rows - mask.maskCellsH)

	/**
	 * Region-bounded version of [findFirstFree] used for both full-page scans and L1/L2-accelerated hollow
	 * pocket probes (`[minCx..maxCx] × [minCy..maxCy]`).
	 */
	fun findFirstFreeInRegion(mask: IslandMask, minCx: Int, maxCx: Int, minCy: Int, maxCy: Int): Int? {
		val startCx = max(0, minCx)
		val endCx = min(maxCx, cols - mask.maskCellsW)
		val startCy = max(0, minCy)
		val endCy = min(maxCy, rows - mask.maskCellsH)
		if (startCx > endCx || startCy > endCy) return null

		val firstCheckRow = mask.firstCheckRow
		val firstBitInRow = mask.firstCheckBit

		var cy = max(startCy, firstNonFullRow - firstCheckRow)
		while (cy <= endCy) {
			val probeY = cy + firstCheckRow
			val probeCoarseRow = (probeY ushr 3) * coarseWordsPerRow
			var cx = max(startCx, rowFirstFree[probeY] - firstBitInRow)
			while (cx <= endCx) {
				val probeX = cx + firstBitInRow
				val bx = probeX ushr 3
				if ((coarseFull[probeCoarseRow + (bx ushr 6)] and (1L shl (bx and 63))) != 0L) {
					cx = ((bx + 1) shl 3) - firstBitInRow
					continue
				}
				val pWord = fine[probeY * wordsPerRow + (probeX ushr 6)]
				if ((pWord and (1L shl (probeX and 63))) != 0L) {
					val shifted = pWord ushr (probeX and 63)
					val inv = shifted.inv()
					val skip = if (inv == 0L) 64 - (probeX and 63) else java.lang.Long.numberOfTrailingZeros(inv)
					cx += max(1, skip)
					continue
				}
				val blocked = blockedShifts(mask, cx, cy)
				if (blocked == 0) {
					return (cx shl 16) or cy
				}
				cx += blocked
			}
			cy++
		}
		return null
	}

	/**
	 * Finds the top-leftmost free core position `(coreCol, coreRow)` in `[minCoreCol..maxCoreCol] × [minCoreRow..maxCoreRow]`
	 * where `probe` (dilated by [grow] cells around [coreMask]) does not collide with any placed tile.
	 * Uses [coreMask]'s guaranteed in-bounds anchor cell for full L1 `coarseFull` + L2 run-skip acceleration.
	 */
	fun findFirstFreeCore(
		coreMask: IslandMask,
		probe: IslandMask,
		grow: Int,
		minCoreCol: Int,
		maxCoreCol: Int,
		minCoreRow: Int,
		maxCoreRow: Int,
	): Int? {
		if (minCoreCol > maxCoreCol || minCoreRow > maxCoreRow) return null
		val anchorY = coreMask.firstCheckRow
		val anchorX = coreMask.firstCheckBit

		var coreRow = max(minCoreRow, firstNonFullRow - anchorY)
		while (coreRow <= maxCoreRow) {
			val probeY = coreRow + anchorY
			val probeCoarseRow = (probeY ushr 3) * coarseWordsPerRow
			var coreCol = max(minCoreCol, rowFirstFree[probeY] - anchorX)
			while (coreCol <= maxCoreCol) {
				val probeX = coreCol + anchorX
				val bx = probeX ushr 3
				if ((coarseFull[probeCoarseRow + (bx ushr 6)] and (1L shl (bx and 63))) != 0L) {
					coreCol = ((bx + 1) shl 3) - anchorX
					continue
				}
				val pWord = fine[probeY * wordsPerRow + (probeX ushr 6)]
				if ((pWord and (1L shl (probeX and 63))) != 0L) {
					val shifted = pWord ushr (probeX and 63)
					val inv = shifted.inv()
					val skip = if (inv == 0L) 64 - (probeX and 63) else java.lang.Long.numberOfTrailingZeros(inv)
					coreCol += max(1, skip)
					continue
				}
				if (!collidesClipped(probe, coreCol - grow, coreRow - grow)) {
					return (coreCol shl 16) or coreRow
				}
				coreCol++
			}
			coreRow++
		}
		return null
	}

	/**
	 * Counts exact remaining free (`0`) cells inside `[x0, x1) × [y0, y1)` using word-level bit operations and
	 * writes the tight enclosing free bounding box `[nx0, ny0, nx1, ny1]` into [outBox]. Used to shrink and prune
	 * saturated hollow pockets in O(words).
	 */
	fun tightFreeBox(x0: Int, y0: Int, x1: Int, y1: Int, outBox: IntArray): Int {
		val cx0 = max(0, x0)
		val cy0 = max(0, y0)
		val cx1 = min(cols, x1)
		val cy1 = min(rows, y1)
		if (cx0 >= cx1 || cy0 >= cy1) {
			outBox[0] = 0; outBox[1] = 0; outBox[2] = 0; outBox[3] = 0
			return 0
		}
		val wStart = cx0 ushr 6
		val wEnd = (cx1 - 1) ushr 6
		val startBit = cx0 and 63
		val endBit = (cx1 - 1) and 63
		val firstMask = -1L shl startBit
		val lastMask = if (endBit == 63) -1L else (1L shl (endBit + 1)) - 1L

		var freeCount = 0
		var nx0 = cx1
		var nx1 = cx0
		var ny0 = cy1
		var ny1 = cy0

		for (y in cy0 until cy1) {
			val rowOff = y * wordsPerRow
			var rowHasFree = false
			for (w in wStart..wEnd) {
				var spanMask = -1L
				if (w == wStart) spanMask = spanMask and firstMask
				if (w == wEnd) spanMask = spanMask and lastMask
				val freeBits = fine[rowOff + w].inv() and spanMask
				if (freeBits == 0L) continue
				rowHasFree = true
				freeCount += java.lang.Long.bitCount(freeBits)
				val baseCol = w shl 6
				val minCol = baseCol + java.lang.Long.numberOfTrailingZeros(freeBits)
				val maxCol = baseCol + 64 - java.lang.Long.numberOfLeadingZeros(freeBits)
				if (minCol < nx0) nx0 = minCol
				if (maxCol > nx1) nx1 = maxCol
			}
			if (rowHasFree) {
				if (y < ny0) ny0 = y
				ny1 = y + 1
			}
		}
		if (freeCount == 0) {
			outBox[0] = 0; outBox[1] = 0; outBox[2] = 0; outBox[3] = 0
		} else {
			outBox[0] = nx0; outBox[1] = ny0; outBox[2] = nx1; outBox[3] = ny1
		}
		return freeCount
	}

	/** Shrinks or removes any [PagePocket] on [pageIdx] intersecting `[bx0, bx1) × [by0, by1)`. */
	fun prunePockets(
		pockets: ArrayList<PagePocket>,
		pageIdx: Int,
		bx0: Int,
		by0: Int,
		bx1: Int,
		by1: Int,
		scratchBox: IntArray,
	) {
		var i = pockets.size - 1
		while (i >= 0) {
			val p = pockets[i]
			if (p.page == pageIdx && bx0 < p.x1 && bx1 > p.x0 && by0 < p.y1 && by1 > p.y0) {
				val free = tightFreeBox(p.x0, p.y0, p.x1, p.y1, scratchBox)
				if (free < 4) {
					pockets.removeAt(i)
				} else {
					p.x0 = scratchBox[0]; p.y0 = scratchBox[1]
					p.x1 = scratchBox[2]; p.y1 = scratchBox[3]
					p.remainingFreeCells = free
				}
			}
			i--
		}
	}
}
