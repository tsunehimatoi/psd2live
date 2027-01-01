/** PNG scanline unfiltering constants, branchless Paeth predictor, and fast in-place/row unfiltering helpers. */
package io.github.psd2live.format.compile.codec

/*
 * PNG scanline filtering (PNG spec §9 Filtering). Each decoded scanline is preceded by a filter-type
 * byte; the filter predicts each byte from already-reconstructed neighbours and stores the residual,
 * so decoding adds the prediction back. All arithmetic is modulo 256 (byte truncation).
 */

public const val FILTER_NONE: Int = 0
public const val FILTER_SUB: Int = 1
public const val FILTER_UP: Int = 2
public const val FILTER_AVERAGE: Int = 3
public const val FILTER_PAETH: Int = 4

/**
 * Reconstructs one scanline in place, undoing the filter of type [filterType].
 * Throws [IllegalArgumentException] for an unknown filter type.
 */
public fun unfilterScanline(
	filterType: Int,
	current: ByteArray,
	previous: ByteArray,
	bytesPerPixel: Int,
) {
	when (filterType) {
		FILTER_NONE -> Unit
		FILTER_SUB -> {
			for (index in current.indices) {
				val left = if (index >= bytesPerPixel) current[index - bytesPerPixel].toInt() and 0xFF else 0
				current[index] = ((current[index].toInt() and 0xFF) + left).toByte()
			}
		}

		FILTER_UP -> {
			for (index in current.indices) {
				val above = previous[index].toInt() and 0xFF
				current[index] = ((current[index].toInt() and 0xFF) + above).toByte()
			}
		}

		FILTER_AVERAGE -> {
			for (index in current.indices) {
				val left = if (index >= bytesPerPixel) current[index - bytesPerPixel].toInt() and 0xFF else 0
				val above = previous[index].toInt() and 0xFF
				current[index] = ((current[index].toInt() and 0xFF) + ((left + above) ushr 1)).toByte()
			}
		}

		FILTER_PAETH -> {
			for (index in current.indices) {
				val left = if (index >= bytesPerPixel) current[index - bytesPerPixel].toInt() and 0xFF else 0
				val above = previous[index].toInt() and 0xFF
				val aboveLeft = if (index >= bytesPerPixel) previous[index - bytesPerPixel].toInt() and 0xFF else 0
				current[index] = ((current[index].toInt() and 0xFF) + paethPredictor(left, above, aboveLeft)).toByte()
			}
		}

		else -> throw IllegalArgumentException("unknown PNG filter type $filterType")
	}
}

/**
 * Branchless Paeth predictor (PNG spec §9.4): picks the neighbour (left, above, or above-left)
 * closest to `left + above - aboveLeft`, breaking ties in favour of left, then above.
 */
@Suppress("NOTHING_TO_INLINE")
public inline fun paethPredictor(left: Int, above: Int, aboveLeft: Int): Int {
	val da = above - aboveLeft
	val db = left - aboveLeft
	val dc = da + db
	val ma = da shr 31
	val pa = (da xor ma) - ma
	val mb = db shr 31
	val pb = (db xor mb) - mb
	val mc = dc shr 31
	val pc = (dc xor mc) - mc
	val mA = ((pa - pb - 1) and (pa - pc - 1)) shr 31
	val mB = (pb - pc - 1) shr 31
	val bc = (above and mB) or (aboveLeft and mB.inv())
	return (left and mA) or (bc and mA.inv())
}

/**
 * Unfilters a scanline directly inside [buf] at `[rowStart, rowStart + stride)` using the previous
 * row immediately before [rowStart] when [hasPrev] is true. Uses a specialized 4-channel loop when
 * `bpp == 4` and [stride] is a positive multiple of 4. Returns false for an unknown filter type.
 */
public fun unfilterInPlace(
	buf: ByteArray,
	rowStart: Int,
	stride: Int,
	bpp: Int,
	filterType: Int,
	hasPrev: Boolean,
): Boolean {
	if (bpp == 4 && stride >= 4 && (stride and 3) == 0) {
		return unfilterRgbaInPlaceFast(buf, rowStart, stride, filterType, hasPrev)
	}
	val rowEnd = rowStart + stride
	when (filterType) {
		FILTER_NONE -> return true
		FILTER_SUB -> {
			for (i in rowStart + bpp until rowEnd) {
				buf[i] = (buf[i] + buf[i - bpp]).toByte()
			}
		}

		FILTER_UP -> {
			if (hasPrev) {
				val prevStart = rowStart - stride
				for (i in 0 until stride) {
					buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
				}
			}
		}

		FILTER_AVERAGE -> {
			if (hasPrev) {
				val prevStart = rowStart - stride
				val firstEnd = minOf(bpp, stride)
				for (i in 0 until firstEnd) {
					buf[rowStart + i] = (buf[rowStart + i] + ((buf[prevStart + i].toInt() and 0xFF) ushr 1)).toByte()
				}
				for (i in bpp until stride) {
					val a = buf[rowStart + i - bpp].toInt() and 0xFF
					val b = buf[prevStart + i].toInt() and 0xFF
					buf[rowStart + i] = (buf[rowStart + i] + ((a + b) ushr 1)).toByte()
				}
			} else {
				for (i in rowStart + bpp until rowEnd) {
					buf[i] = (buf[i] + ((buf[i - bpp].toInt() and 0xFF) ushr 1)).toByte()
				}
			}
		}

		FILTER_PAETH -> {
			if (hasPrev) {
				val prevStart = rowStart - stride
				val firstEnd = minOf(bpp, stride)
				for (i in 0 until firstEnd) {
					buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
				}
				for (i in bpp until stride) {
					val a = buf[rowStart + i - bpp].toInt() and 0xFF
					val b = buf[prevStart + i].toInt() and 0xFF
					val c = buf[prevStart + i - bpp].toInt() and 0xFF
					buf[rowStart + i] = (buf[rowStart + i] + paethPredictor(a, b, c)).toByte()
				}
			} else {
				// Row 0 Paeth (b = 0, c = 0) reduces identically to Sub.
				for (i in rowStart + bpp until rowEnd) {
					buf[i] = (buf[i] + buf[i - bpp]).toByte()
				}
			}
		}

		else -> return false
	}
	return true
}

/**
 * Unfilters a separate [row] buffer against [prev] over `[0, stride)`. Uses a specialized
 * 3-channel loop when `bpp == 3` and [stride] is a positive multiple of 3. Returns false for an
 * unknown filter type.
 */
public fun unfilterRow(
	row: ByteArray,
	prev: ByteArray,
	stride: Int,
	bpp: Int,
	filterType: Int,
	hasPrev: Boolean,
): Boolean {
	if (bpp == 3 && stride >= 3 && stride % 3 == 0) {
		return unfilterRgbRowFast(row, prev, stride, filterType, hasPrev)
	}
	when (filterType) {
		FILTER_NONE -> return true
		FILTER_SUB -> for (i in bpp until stride) row[i] = (row[i] + row[i - bpp]).toByte()
		FILTER_UP -> if (hasPrev) for (i in 0 until stride) row[i] = (row[i] + prev[i]).toByte()
		FILTER_AVERAGE -> {
			if (hasPrev) {
				val firstEnd = minOf(bpp, stride)
				for (i in 0 until firstEnd) row[i] = (row[i] + ((prev[i].toInt() and 0xFF) ushr 1)).toByte()
				for (i in bpp until stride) {
					val a = row[i - bpp].toInt() and 0xFF
					val b = prev[i].toInt() and 0xFF
					row[i] = (row[i] + ((a + b) ushr 1)).toByte()
				}
			} else {
				for (i in bpp until stride) row[i] = (row[i] + ((row[i - bpp].toInt() and 0xFF) ushr 1)).toByte()
			}
		}

		FILTER_PAETH -> {
			if (hasPrev) {
				val firstEnd = minOf(bpp, stride)
				for (i in 0 until firstEnd) row[i] = (row[i] + prev[i]).toByte()
				for (i in bpp until stride) {
					val a = row[i - bpp].toInt() and 0xFF
					val b = prev[i].toInt() and 0xFF
					val c = prev[i - bpp].toInt() and 0xFF
					row[i] = (row[i] + paethPredictor(a, b, c)).toByte()
				}
			} else {
				for (i in bpp until stride) row[i] = (row[i] + row[i - bpp]).toByte()
			}
		}

		else -> return false
	}
	return true
}

private fun unfilterRgbaInPlaceFast(
	buf: ByteArray,
	rowStart: Int,
	stride: Int,
	filterType: Int,
	hasPrev: Boolean,
): Boolean {
	val rowEnd = rowStart + stride
	when (filterType) {
		FILTER_NONE -> return true
		FILTER_SUB -> {
			var a0 = buf[rowStart].toInt()
			var a1 = buf[rowStart + 1].toInt()
			var a2 = buf[rowStart + 2].toInt()
			var a3 = buf[rowStart + 3].toInt()
			var pos = rowStart + 4
			while (pos < rowEnd) {
				a0 += buf[pos].toInt(); buf[pos] = a0.toByte()
				a1 += buf[pos + 1].toInt(); buf[pos + 1] = a1.toByte()
				a2 += buf[pos + 2].toInt(); buf[pos + 2] = a2.toByte()
				a3 += buf[pos + 3].toInt(); buf[pos + 3] = a3.toByte()
				pos += 4
			}
		}

		FILTER_UP -> {
			if (hasPrev) {
				val prevStart = rowStart - stride
				for (i in 0 until stride) {
					buf[rowStart + i] = (buf[rowStart + i] + buf[prevStart + i]).toByte()
				}
			}
		}

		FILTER_AVERAGE -> {
			if (hasPrev) {
				var prev = rowStart - stride
				var a0 = (buf[rowStart].toInt() + ((buf[prev].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart] = a0.toByte()
				var a1 = (buf[rowStart + 1].toInt() + ((buf[prev + 1].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 1] = a1.toByte()
				var a2 = (buf[rowStart + 2].toInt() + ((buf[prev + 2].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 2] = a2.toByte()
				var a3 = (buf[rowStart + 3].toInt() + ((buf[prev + 3].toInt() and 0xFF) ushr 1)) and 0xFF; buf[rowStart + 3] = a3.toByte()
				var pos = rowStart + 4
				prev += 4
				while (pos < rowEnd) {
					a0 = (buf[pos].toInt() + ((a0 + (buf[prev].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos] = a0.toByte()
					a1 = (buf[pos + 1].toInt() + ((a1 + (buf[prev + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 1] = a1.toByte()
					a2 = (buf[pos + 2].toInt() + ((a2 + (buf[prev + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 2] = a2.toByte()
					a3 = (buf[pos + 3].toInt() + ((a3 + (buf[prev + 3].toInt() and 0xFF)) ushr 1)) and 0xFF; buf[pos + 3] = a3.toByte()
					pos += 4
					prev += 4
				}
			} else {
				var a0 = buf[rowStart].toInt() and 0xFF
				var a1 = buf[rowStart + 1].toInt() and 0xFF
				var a2 = buf[rowStart + 2].toInt() and 0xFF
				var a3 = buf[rowStart + 3].toInt() and 0xFF
				var pos = rowStart + 4
				while (pos < rowEnd) {
					a0 = (buf[pos].toInt() + (a0 ushr 1)) and 0xFF; buf[pos] = a0.toByte()
					a1 = (buf[pos + 1].toInt() + (a1 ushr 1)) and 0xFF; buf[pos + 1] = a1.toByte()
					a2 = (buf[pos + 2].toInt() + (a2 ushr 1)) and 0xFF; buf[pos + 2] = a2.toByte()
					a3 = (buf[pos + 3].toInt() + (a3 ushr 1)) and 0xFF; buf[pos + 3] = a3.toByte()
					pos += 4
				}
			}
		}

		FILTER_PAETH -> {
			if (hasPrev) {
				var prev = rowStart - stride
				var c0 = buf[prev].toInt() and 0xFF
				var c1 = buf[prev + 1].toInt() and 0xFF
				var c2 = buf[prev + 2].toInt() and 0xFF
				var c3 = buf[prev + 3].toInt() and 0xFF
				var a0 = (buf[rowStart].toInt() + c0) and 0xFF; buf[rowStart] = a0.toByte()
				var a1 = (buf[rowStart + 1].toInt() + c1) and 0xFF; buf[rowStart + 1] = a1.toByte()
				var a2 = (buf[rowStart + 2].toInt() + c2) and 0xFF; buf[rowStart + 2] = a2.toByte()
				var a3 = (buf[rowStart + 3].toInt() + c3) and 0xFF; buf[rowStart + 3] = a3.toByte()
				var pos = rowStart + 4
				prev += 4
				while (pos < rowEnd) {
					val b0 = buf[prev].toInt() and 0xFF
					val b1 = buf[prev + 1].toInt() and 0xFF
					val b2 = buf[prev + 2].toInt() and 0xFF
					val b3 = buf[prev + 3].toInt() and 0xFF
					a0 = (buf[pos].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; buf[pos] = a0.toByte(); c0 = b0
					a1 = (buf[pos + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; buf[pos + 1] = a1.toByte(); c1 = b1
					a2 = (buf[pos + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; buf[pos + 2] = a2.toByte(); c2 = b2
					a3 = (buf[pos + 3].toInt() + paethPredictor(a3, b3, c3)) and 0xFF; buf[pos + 3] = a3.toByte(); c3 = b3
					pos += 4
					prev += 4
				}
			} else {
				// Row 0 Paeth (b = 0, c = 0) reduces identically to Sub.
				var a0 = buf[rowStart].toInt()
				var a1 = buf[rowStart + 1].toInt()
				var a2 = buf[rowStart + 2].toInt()
				var a3 = buf[rowStart + 3].toInt()
				var pos = rowStart + 4
				while (pos < rowEnd) {
					a0 += buf[pos].toInt(); buf[pos] = a0.toByte()
					a1 += buf[pos + 1].toInt(); buf[pos + 1] = a1.toByte()
					a2 += buf[pos + 2].toInt(); buf[pos + 2] = a2.toByte()
					a3 += buf[pos + 3].toInt(); buf[pos + 3] = a3.toByte()
					pos += 4
				}
			}
		}

		else -> return false
	}
	return true
}

private fun unfilterRgbRowFast(
	row: ByteArray,
	prev: ByteArray,
	stride: Int,
	filterType: Int,
	hasPrev: Boolean,
): Boolean {
	when (filterType) {
		FILTER_NONE -> return true
		FILTER_SUB -> {
			var a0 = row[0].toInt()
			var a1 = row[1].toInt()
			var a2 = row[2].toInt()
			var i = 3
			while (i < stride) {
				a0 += row[i].toInt(); row[i] = a0.toByte()
				a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
				a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
				i += 3
			}
		}

		FILTER_UP -> {
			if (hasPrev) {
				for (i in 0 until stride) row[i] = (row[i] + prev[i]).toByte()
			}
		}

		FILTER_AVERAGE -> {
			if (hasPrev) {
				var a0 = (row[0].toInt() + ((prev[0].toInt() and 0xFF) ushr 1)) and 0xFF; row[0] = a0.toByte()
				var a1 = (row[1].toInt() + ((prev[1].toInt() and 0xFF) ushr 1)) and 0xFF; row[1] = a1.toByte()
				var a2 = (row[2].toInt() + ((prev[2].toInt() and 0xFF) ushr 1)) and 0xFF; row[2] = a2.toByte()
				var i = 3
				while (i < stride) {
					a0 = (row[i].toInt() + ((a0 + (prev[i].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i] = a0.toByte()
					a1 = (row[i + 1].toInt() + ((a1 + (prev[i + 1].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
					a2 = (row[i + 2].toInt() + ((a2 + (prev[i + 2].toInt() and 0xFF)) ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
					i += 3
				}
			} else {
				var a0 = row[0].toInt() and 0xFF
				var a1 = row[1].toInt() and 0xFF
				var a2 = row[2].toInt() and 0xFF
				var i = 3
				while (i < stride) {
					a0 = (row[i].toInt() + (a0 ushr 1)) and 0xFF; row[i] = a0.toByte()
					a1 = (row[i + 1].toInt() + (a1 ushr 1)) and 0xFF; row[i + 1] = a1.toByte()
					a2 = (row[i + 2].toInt() + (a2 ushr 1)) and 0xFF; row[i + 2] = a2.toByte()
					i += 3
				}
			}
		}

		FILTER_PAETH -> {
			if (hasPrev) {
				var c0 = prev[0].toInt() and 0xFF
				var c1 = prev[1].toInt() and 0xFF
				var c2 = prev[2].toInt() and 0xFF
				var a0 = (row[0].toInt() + c0) and 0xFF; row[0] = a0.toByte()
				var a1 = (row[1].toInt() + c1) and 0xFF; row[1] = a1.toByte()
				var a2 = (row[2].toInt() + c2) and 0xFF; row[2] = a2.toByte()
				var i = 3
				while (i < stride) {
					val b0 = prev[i].toInt() and 0xFF
					val b1 = prev[i + 1].toInt() and 0xFF
					val b2 = prev[i + 2].toInt() and 0xFF
					a0 = (row[i].toInt() + paethPredictor(a0, b0, c0)) and 0xFF; row[i] = a0.toByte(); c0 = b0
					a1 = (row[i + 1].toInt() + paethPredictor(a1, b1, c1)) and 0xFF; row[i + 1] = a1.toByte(); c1 = b1
					a2 = (row[i + 2].toInt() + paethPredictor(a2, b2, c2)) and 0xFF; row[i + 2] = a2.toByte(); c2 = b2
					i += 3
				}
			} else {
				var a0 = row[0].toInt()
				var a1 = row[1].toInt()
				var a2 = row[2].toInt()
				var i = 3
				while (i < stride) {
					a0 += row[i].toInt(); row[i] = a0.toByte()
					a1 += row[i + 1].toInt(); row[i + 1] = a1.toByte()
					a2 += row[i + 2].toInt(); row[i + 2] = a2.toByte()
					i += 3
				}
			}
		}

		else -> return false
	}
	return true
}
