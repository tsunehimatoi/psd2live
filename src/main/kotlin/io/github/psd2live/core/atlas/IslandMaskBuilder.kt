package io.github.psd2live.core.atlas

import io.github.psd2live.document.atlas.AtlasIslandKind
import io.github.psd2live.document.atlas.AtlasIslandPlacement
import io.github.psd2live.document.atlas.AtlasPackConfig
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Bitmask representation of one island at a specific `(scale, rotationDeg)`, already dilated by `marginCells`. */
internal class IslandMask(
	val corePixelW: Int,
	val corePixelH: Int,
	val coreCellsW: Int,
	val coreCellsH: Int,
	val marginCells: Int,
	val maskCellsW: Int,
	val maskCellsH: Int,
	val wordsPerRow: Int,
	val words: LongArray,
	val checkOrder: IntArray,
	val occupiedCells: Int,
	val localPockets: List<LocalPocket>,
	val rotationDeg: Float,
	val scaleX: Float,
	val scaleY: Float,
	/** Center offset `((minX + maxX) / 2, (minY + maxY) / 2)` of the rotated polygon AABB relative to source center. */
	val rotatedOffsetX: Float = 0f,
	val rotatedOffsetY: Float = 0f,
) {
	val firstCheckRow: Int = checkOrder.firstOrNull() ?: 0
	val firstCheckBit: Int = run {
		val rowOff = firstCheckRow * wordsPerRow
		var bit = 0
		for (w in 0 until wordsPerRow) {
			val mw = words[rowOff + w]
			if (mw != 0L) {
				bit = (w shl 6) + java.lang.Long.numberOfTrailingZeros(mw)
				break
			}
		}
		bit
	}
}

internal data class LocalPocket(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val freeCells: Int)

internal class PagePocket(
	val page: Int,
	var x0: Int,
	var y0: Int,
	var x1: Int,
	var y1: Int,
	var remainingFreeCells: Int,
)

/**
 * Cached base rasterized core shape of one `(island, angle)` at its reference `fit = 1.0` scale, allowing binary
 * search steps (`fit < 1.0`) to downsample in O(cells) instead of re-rasterizing all mesh triangles up to 10×.
 */
internal class BaseIslandCore(
	val rotationDeg: Float,
	val baseScale: Float,
	val baseSpanX: Float,
	val baseSpanY: Float,
	val baseRotatedOffsetX: Float,
	val baseRotatedOffsetY: Float,
	val coreCellsW: Int,
	val coreCellsH: Int,
	val core: BooleanArray?,
	val mayHaveHoles: Boolean,
)

/**
 * Builds dilated 64-bit cell bitmasks, caches base rasterizations for fast binary search scaling, and extracts
 * interior hollow pockets for [HollowBitmaskPacker].
 */
internal object IslandMaskBuilder {
	fun ceilDiv(a: Int, b: Int): Int = if (a <= 0) 0 else (a + b - 1) / b

	/**
	 * Builds the reference core rasterization for `(island, rotationDeg)` at `(scaleX, scaleY)`.
	 * Computes exact rotated polygon bounding box & center offset `(rotatedOffsetX, rotatedOffsetY)` so asymmetric
	 * polygons in `FREE_ANGLE` mode never clip or shift UVs out of bounds.
	 */
	fun buildBaseCore(
		island: UvIsland,
		rotationDeg: Float,
		scaleX: Float,
		config: AtlasPackConfig,
		scaleY: Float = scaleX,
	): BaseIslandCore {
		val cell = config.cellSizePx
		val scaledW = max(1f, island.sourceWidth * scaleX)
		val scaledH = max(1f, island.sourceHeight * scaleY)
		val normDeg = AtlasIslandPlacement.normalizeAngleDeg(rotationDeg)

		val spanX: Float
		val spanY: Float
		val rotOffX: Float
		val rotOffY: Float
		val cosA: Float
		val sinA: Float
		when (normDeg) {
			0f, 180f -> {
				spanX = scaledW; spanY = scaledH
				rotOffX = 0f; rotOffY = 0f
				cosA = if (normDeg == 0f) 1f else -1f; sinA = 0f
			}
			90f, -90f -> {
				spanX = scaledH; spanY = scaledW
				rotOffX = 0f; rotOffY = 0f
				cosA = 0f; sinA = if (normDeg == 90f) 1f else -1f
			}
			else -> {
				val rad = Math.toRadians(normDeg.toDouble())
				cosA = cos(rad).toFloat(); sinA = sin(rad).toFloat()
				val pts = if (island.localUvs.size >= 6) island.localUvs else floatArrayOf(
					0f, 0f, island.sourceWidth.toFloat(), 0f,
					island.sourceWidth.toFloat(), island.sourceHeight.toFloat(), 0f, island.sourceHeight.toFloat(),
				)
				val cx = scaledW * 0.5f; val cy = scaledH * 0.5f
				var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
				var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
				var i = 0
				while (i + 1 < pts.size) {
					val dx = pts[i] * scaleX - cx
					val dy = pts[i + 1] * scaleY - cy
					val rx = dx * cosA - dy * sinA
					val ry = dx * sinA + dy * cosA
					if (rx < minX) minX = rx; if (rx > maxX) maxX = rx
					if (ry < minY) minY = ry; if (ry > maxY) maxY = ry
					i += 2
				}
				spanX = max(1f, maxX - minX)
				spanY = max(1f, maxY - minY)
				rotOffX = (minX + maxX) * 0.5f
				rotOffY = (minY + maxY) * 0.5f
			}
		}

		val corePixelW = ceil(spanX).toInt().coerceAtLeast(1)
		val corePixelH = ceil(spanY).toInt().coerceAtLeast(1)
		val coreCellsW = ceilDiv(corePixelW, cell)
		val coreCellsH = ceilDiv(corePixelH, cell)
		val isFullRect = island.localIndices.size < 3 || island.kind != AtlasIslandKind.NORMAL
		val mayHaveHoles = !isFullRect && (island.hasHollowInterior || island.localIndices.size >= 18)

		val core = if (isFullRect) {
			null
		} else {
			rasterizeTrianglesConservative(
				uvs = island.localUvs,
				indices = island.localIndices,
				scaleX = scaleX,
				scaleY = scaleY,
				srcCx = scaledW * 0.5f,
				srcCy = scaledH * 0.5f,
				dstCx = corePixelW * 0.5f,
				dstCy = corePixelH * 0.5f,
				rotOffX = rotOffX,
				rotOffY = rotOffY,
				cosA = cosA,
				sinA = sinA,
				coreCellsW = coreCellsW,
				coreCellsH = coreCellsH,
				cell = cell,
			)
		}

		return BaseIslandCore(
			rotationDeg = normDeg,
			baseScale = scaleX,
			baseSpanX = spanX,
			baseSpanY = spanY,
			baseRotatedOffsetX = rotOffX,
			baseRotatedOffsetY = rotOffY,
			coreCellsW = coreCellsW,
			coreCellsH = coreCellsH,
			core = core,
			mayHaveHoles = mayHaveHoles,
		)
	}

	/** Builds a dilated [IslandMask] from [base], reusing exact core at `ratio == 1` or downsampling in O(cells). */
	fun buildScaledMaskFromBase(
		base: BaseIslandCore,
		scale: Float,
		config: AtlasPackConfig,
		scaleY: Float = scale,
	): IslandMask {
		val cell = config.cellSizePx
		val marginCells = ceilDiv(config.safetyMarginPx, cell)
		val ratio = if (base.baseScale > 1e-6f) scale / base.baseScale else 1f
		val isSameScale = abs(ratio - 1f) < 1e-6f
		val corePixelW = ceil(max(1f, base.baseSpanX * ratio)).toInt().coerceAtLeast(1)
		val corePixelH = ceil(max(1f, base.baseSpanY * ratio)).toInt().coerceAtLeast(1)
		val coreCellsW = ceilDiv(corePixelW, cell)
		val coreCellsH = ceilDiv(corePixelH, cell)
		val rotOffX = base.baseRotatedOffsetX * ratio
		val rotOffY = base.baseRotatedOffsetY * ratio

		val baseCore = base.core
		val core: BooleanArray? = when {
			baseCore == null -> null
			isSameScale && coreCellsW == base.coreCellsW && coreCellsH == base.coreCellsH -> baseCore
			else -> downsampleCoreConservative(baseCore, base.coreCellsW, base.coreCellsH, coreCellsW, coreCellsH)
		}

		return buildMaskFromCore(
			core = core,
			corePixelW = corePixelW,
			corePixelH = corePixelH,
			coreCellsW = coreCellsW,
			coreCellsH = coreCellsH,
			marginCells = marginCells,
			rotationDeg = base.rotationDeg,
			scaleX = scale,
			scaleY = scaleY,
			rotatedOffsetX = rotOffX,
			rotatedOffsetY = rotOffY,
			allowHollowNesting = config.allowHollowNesting && base.mayHaveHoles,
		)
	}

	fun buildMask(
		island: UvIsland,
		rotationDeg: Float,
		scaleX: Float,
		scaleY: Float,
		config: AtlasPackConfig,
	): IslandMask {
		val base = buildBaseCore(island, rotationDeg, scaleX, config, scaleY)
		return buildScaledMaskFromBase(base, scaleX, config, scaleY)
	}

	private fun rasterizeTrianglesConservative(
		uvs: FloatArray,
		indices: IntArray,
		scaleX: Float,
		scaleY: Float,
		srcCx: Float,
		srcCy: Float,
		dstCx: Float,
		dstCy: Float,
		rotOffX: Float,
		rotOffY: Float,
		cosA: Float,
		sinA: Float,
		coreCellsW: Int,
		coreCellsH: Int,
		cell: Int,
	): BooleanArray {
		val core = BooleanArray(coreCellsW * coreCellsH)
		val invCell = 1f / cell
		val shiftX = dstCx - rotOffX
		val shiftY = dstCy - rotOffY
		val uvSize = uvs.size

		var t = 0
		while (t + 2 < indices.size) {
			val ia = indices[t] * 2; val ib = indices[t + 1] * 2; val ic = indices[t + 2] * 2
			t += 3
			if (ia < 0 || ia + 1 >= uvSize || ib < 0 || ib + 1 >= uvSize || ic < 0 || ic + 1 >= uvSize) continue

			val ax0 = uvs[ia] * scaleX - srcCx; val ay0 = uvs[ia + 1] * scaleY - srcCy
			val bx0 = uvs[ib] * scaleX - srcCx; val by0 = uvs[ib + 1] * scaleY - srcCy
			val cx0 = uvs[ic] * scaleX - srcCx; val cy0 = uvs[ic + 1] * scaleY - srcCy

			val ax = (ax0 * cosA - ay0 * sinA + shiftX) * invCell
			val ay = (ax0 * sinA + ay0 * cosA + shiftY) * invCell
			val bx = (bx0 * cosA - by0 * sinA + shiftX) * invCell
			val by = (bx0 * sinA + by0 * cosA + shiftY) * invCell
			val cxp = (cx0 * cosA - cy0 * sinA + shiftX) * invCell
			val cyp = (cx0 * sinA + cy0 * cosA + shiftY) * invCell

			val minX = floor(min(ax, min(bx, cxp))).toInt().coerceIn(0, coreCellsW - 1)
			val maxX = ceil(max(ax, max(bx, cxp))).toInt().coerceIn(0, coreCellsW - 1)
			val minY = floor(min(ay, min(by, cyp))).toInt().coerceIn(0, coreCellsH - 1)
			val maxY = ceil(max(ay, max(by, cyp))).toInt().coerceIn(0, coreCellsH - 1)

			val area2 = (by - cyp) * (ax - cxp) + (cxp - bx) * (ay - cyp)
			if (abs(area2) < 1e-6f) {
				for (y in minY..maxY) {
					val rowOff = y * coreCellsW
					for (x in minX..maxX) core[rowOff + x] = true
				}
				continue
			}

			val sign = if (area2 > 0f) 1f else -1f
			val g0x = sign * (by - cyp); val g0y = sign * (cxp - bx)
			val g1x = sign * (cyp - ay); val g1y = sign * (ax - cxp)
			val g2x = sign * (ay - by); val g2y = sign * (bx - ax)
			val pad0 = -0.5f * (abs(g0x) + abs(g0y)) - 1e-4f
			val pad1 = -0.5f * (abs(g1x) + abs(g1y)) - 1e-4f
			val pad2 = -0.5f * (abs(g2x) + abs(g2y)) - 1e-4f

			val startPx = minX + 0.5f
			val startPy = minY + 0.5f
			var rowE0 = g0x * (startPx - cxp) + g0y * (startPy - cyp)
			var rowE1 = g1x * (startPx - cxp) + g1y * (startPy - cyp)
			var rowE2 = g2x * (startPx - ax) + g2y * (startPy - ay)

			for (y in minY..maxY) {
				val rowOff = y * coreCellsW
				var e0 = rowE0; var e1 = rowE1; var e2 = rowE2
				for (x in minX..maxX) {
					if (e0 >= pad0 && e1 >= pad1 && e2 >= pad2) core[rowOff + x] = true
					e0 += g0x; e1 += g1x; e2 += g2x
				}
				rowE0 += g0y; rowE1 += g1y; rowE2 += g2y
			}
		}
		return core
	}

	private fun downsampleCoreConservative(src: BooleanArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): BooleanArray {
		val dst = BooleanArray(dstW * dstH)
		val scaleX = srcW.toFloat() / dstW.toFloat()
		val scaleY = srcH.toFloat() / dstH.toFloat()
		val sx0Table = IntArray(dstW) { x -> floor(x * scaleX).toInt().coerceIn(0, srcW - 1) }
		val sx1Table = IntArray(dstW) { x -> (ceil((x + 1) * scaleX).toInt() - 1).coerceIn(sx0Table[x], srcW - 1) }
		for (y in 0 until dstH) {
			val sy0 = floor(y * scaleY).toInt().coerceIn(0, srcH - 1)
			val sy1 = (ceil((y + 1) * scaleY).toInt() - 1).coerceIn(sy0, srcH - 1)
			val dstRow = y * dstW
			for (x in 0 until dstW) {
				val sx0 = sx0Table[x]; val sx1 = sx1Table[x]
				var hit = false
				var sy = sy0
				while (sy <= sy1 && !hit) {
					val srcRow = sy * srcW
					var sx = sx0
					while (sx <= sx1) {
						if (src[srcRow + sx]) { hit = true; break }
						sx++
					}
					sy++
				}
				if (hit) dst[dstRow + x] = true
			}
		}
		return dst
	}

	private fun buildMaskFromCore(
		core: BooleanArray?,
		corePixelW: Int,
		corePixelH: Int,
		coreCellsW: Int,
		coreCellsH: Int,
		marginCells: Int,
		rotationDeg: Float,
		scaleX: Float,
		scaleY: Float,
		rotatedOffsetX: Float,
		rotatedOffsetY: Float,
		allowHollowNesting: Boolean,
	): IslandMask {
		val maskW = coreCellsW + marginCells * 2
		val maskH = coreCellsH + marginCells * 2
		val wordsPerRow = (maskW + 63) ushr 6

		if (core == null) {
			val words = buildSolidRectWords(maskW, maskH, wordsPerRow)
			return IslandMask(
				corePixelW, corePixelH, coreCellsW, coreCellsH, marginCells, maskW, maskH, wordsPerRow,
				words, solidRectOrder(maskH), maskW * maskH, emptyList(),
				rotationDeg, scaleX, scaleY, rotatedOffsetX, rotatedOffsetY,
			)
		}

		val dilated: BooleanArray = if (marginCells == 0) {
			core
		} else {
			val out = BooleanArray(maskW * maskH)
			val horiz = BooleanArray(maskW * coreCellsH)
			val windowSpan = 2 * marginCells + 1
			for (y in 0 until coreCellsH) {
				val srcRow = y * coreCellsW; val dstRow = y * maskW
				var runCount = 0
				for (x in 0 until maskW) {
					val remX = x - windowSpan
					if (x < coreCellsW && core[srcRow + x]) runCount++
					if (remX >= 0 && remX < coreCellsW && core[srcRow + remX]) runCount--
					if (runCount > 0) horiz[dstRow + x] = true
				}
			}
			for (x in 0 until maskW) {
				var runCount = 0
				for (y in 0 until maskH) {
					val remY = y - windowSpan
					if (y < coreCellsH && horiz[y * maskW + x]) runCount++
					if (remY >= 0 && remY < coreCellsH && horiz[remY * maskW + x]) runCount--
					if (runCount > 0) out[y * maskW + x] = true
				}
			}
			out
		}

		val words = LongArray(maskH * wordsPerRow)
		var occupied = 0
		val rowPop = IntArray(maskH)
		for (y in 0 until maskH) {
			val rowOff = y * maskW; val wRowOff = y * wordsPerRow
			var pop = 0
			for (x in 0 until maskW) {
				if (dilated[rowOff + x]) {
					words[wRowOff + (x ushr 6)] = words[wRowOff + (x ushr 6)] or (1L shl (x and 63))
					pop++
				}
			}
			rowPop[y] = pop; occupied += pop
		}

		val checkOrder = (0 until maskH).filter { rowPop[it] > 0 }
			.sortedWith(compareByDescending<Int> { if (it == 0 || it == maskH - 1) Int.MAX_VALUE else rowPop[it] })
			.toIntArray()

		val localPockets = if (allowHollowNesting && occupied < maskW * maskH - 4 && maskW >= 4 && maskH >= 4) {
			extractLocalHollowPockets(dilated, maskW, maskH)
		} else emptyList()

		return IslandMask(
			corePixelW, corePixelH, coreCellsW, coreCellsH, marginCells, maskW, maskH, wordsPerRow,
			words, checkOrder, occupied, localPockets,
			rotationDeg, scaleX, scaleY, rotatedOffsetX, rotatedOffsetY,
		)
	}

	private fun buildSolidRectWords(wCells: Int, hCells: Int, wpr: Int): LongArray {
		val words = LongArray(hCells * wpr)
		val fullWords = wCells ushr 6
		val remBits = wCells and 63
		val tailMask = if (remBits == 0) 0L else (1L shl remBits) - 1L
		for (y in 0 until hCells) {
			val rowOff = y * wpr
			for (w in 0 until fullWords) words[rowOff + w] = -1L
			if (remBits > 0) words[rowOff + fullWords] = tailMask
		}
		return words
	}

	private fun solidRectOrder(hCells: Int): IntArray = IntArray(hCells) { idx ->
		when {
			idx == 0 -> 0
			idx == 1 && hCells > 1 -> hCells - 1
			else -> idx - 1
		}
	}

	fun solidRectMask(wCells: Int, hCells: Int, cellSizePx: Int = AtlasPackConfig.DEFAULT_CELL_SIZE_PX): IslandMask {
		val wpr = (wCells + 63) ushr 6
		return IslandMask(
			wCells * cellSizePx, hCells * cellSizePx, wCells, hCells, 0, wCells, hCells, wpr,
			buildSolidRectWords(wCells, hCells, wpr), solidRectOrder(hCells), wCells * hCells,
			emptyList(), 0f, 1f, 1f,
		)
	}

	fun extractLocalHollowPockets(dilated: BooleanArray, w: Int, h: Int): List<LocalPocket> {
		val outside = BooleanArray(w * h)
		val queue = IntArray(w * h)
		var head = 0; var tail = 0
		fun push(idx: Int) {
			if (!dilated[idx] && !outside[idx]) { outside[idx] = true; queue[tail++] = idx }
		}
		for (x in 0 until w) { push(x); push((h - 1) * w + x) }
		for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
		while (head < tail) {
			val cur = queue[head++]
			val x = cur % w; val y = cur / w
			if (x > 0) push(cur - 1)
			if (x + 1 < w) push(cur + 1)
			if (y > 0) push(cur - w)
			if (y + 1 < h) push(cur + w)
		}

		val pockets = ArrayList<LocalPocket>()
		val seen = BooleanArray(w * h)
		for (start in dilated.indices) {
			if (dilated[start] || outside[start] || seen[start]) continue
			head = 0; tail = 0
			seen[start] = true; queue[tail++] = start
			var x0 = w; var y0 = h; var x1 = 0; var y1 = 0; var count = 0
			while (head < tail) {
				val cur = queue[head++]
				val x = cur % w; val y = cur / w
				count++
				if (x < x0) x0 = x; if (x + 1 > x1) x1 = x + 1
				if (y < y0) y0 = y; if (y + 1 > y1) y1 = y + 1
				if (x > 0 && !dilated[cur - 1] && !outside[cur - 1] && !seen[cur - 1]) { seen[cur - 1] = true; queue[tail++] = cur - 1 }
				if (x + 1 < w && !dilated[cur + 1] && !outside[cur + 1] && !seen[cur + 1]) { seen[cur + 1] = true; queue[tail++] = cur + 1 }
				if (y > 0 && !dilated[cur - w] && !outside[cur - w] && !seen[cur - w]) { seen[cur - w] = true; queue[tail++] = cur - w }
				if (y + 1 < h && !dilated[cur + w] && !outside[cur + w] && !seen[cur + w]) { seen[cur + w] = true; queue[tail++] = cur + w }
			}
			if (count >= 4) pockets += LocalPocket(x0, y0, x1, y1, count)
		}
		return pockets
	}
}
