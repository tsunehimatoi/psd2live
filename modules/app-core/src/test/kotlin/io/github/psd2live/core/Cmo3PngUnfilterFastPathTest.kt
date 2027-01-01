/**
 * Verifies CMO3 PNG scanline unfilter fast paths match reference decoding for bpp=3 and bpp=4.
 */
package io.github.psd2live.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import io.github.psd2live.core.import.Cmo3ModelImport

class Cmo3PngUnfilterFastPathTest {
	private fun referencePaeth(a: Int, b: Int, c: Int): Int {
		val p = a + b - c
		val pa = abs(p - a)
		val pb = abs(p - b)
		val pc = abs(p - c)
		return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
	}

	private fun filterRows(raw: ByteArray, width: Int, height: Int, bpp: Int, filters: IntArray): Array<ByteArray> {
		val stride = width * bpp
		return Array(height) { y ->
			val filter = filters[y]
			val dst = ByteArray(stride)
			val srcRow = y * stride
			val prevRow = (y - 1) * stride
			for (i in 0 until stride) {
				val cur = raw[srcRow + i].toInt() and 0xFF
				val a = if (i >= bpp) raw[srcRow + i - bpp].toInt() and 0xFF else 0
				val b = if (y > 0) raw[prevRow + i].toInt() and 0xFF else 0
				val c = if (y > 0 && i >= bpp) raw[prevRow + i - bpp].toInt() and 0xFF else 0
				val pred = when (filter) {
					0 -> 0
					1 -> a
					2 -> b
					3 -> (a + b) ushr 1
					else -> referencePaeth(a, b, c)
				}
				dst[i] = ((cur - pred) and 0xFF).toByte()
			}
			dst
		}
	}

	@Test
	fun unfilterInPlaceBpp4IsBitExactAcrossAllFiveFiltersIncludingRow0AndEdgeBytes() {
		val edgePalette = intArrayOf(0, 1, 2, 126, 127, 128, 129, 253, 254, 255)
		val width = 23
		val height = 10
		val stride = width * 4
		val expected = ByteArray(stride * height) { i ->
			if (i < stride * 2) edgePalette[(i * 7 + i / 4) % edgePalette.size].toByte()
			else ((i * 73 + (i / 4) * 31 + 19) and 0xFF).toByte()
		}
		// Test every filter type as row 0 (hasPrev=false) and on subsequent rows (hasPrev=true)
		for (firstFilter in 0..4) {
			val filters = IntArray(height) { y -> (firstFilter + y) % 5 }
			val filteredRows = filterRows(expected, width, height, bpp = 4, filters)
			val buf = ByteArray(stride * height)
			for (y in 0 until height) {
				System.arraycopy(filteredRows[y], 0, buf, y * stride, stride)
				assertTrue(Cmo3ModelImport.unfilterInPlace(buf, y * stride, stride, bpp = 4, filterType = filters[y], hasPrev = y > 0))
			}
			assertContentEquals(expected, buf, "Mismatch for bpp=4 with firstFilter=$firstFilter")
		}
	}

	@Test
	fun unfilterRowBpp3IsBitExactAcrossAllFiveFiltersIncludingRow0AndEdgeBytes() {
		val edgePalette = intArrayOf(0, 1, 2, 127, 128, 254, 255)
		val width = 21
		val height = 10
		val stride = width * 3
		val expected = ByteArray(stride * height) { i ->
			if (i < stride * 2) edgePalette[(i * 5 + i / 3) % edgePalette.size].toByte()
			else ((i * 61 + (i / 3) * 17 + 13) and 0xFF).toByte()
		}
		for (firstFilter in 0..4) {
			val filters = IntArray(height) { y -> (firstFilter + y) % 5 }
			val filteredRows = filterRows(expected, width, height, bpp = 3, filters)
			var prev = ByteArray(stride)
			val actual = ByteArray(stride * height)
			for (y in 0 until height) {
				val row = filteredRows[y].copyOf()
				assertTrue(Cmo3ModelImport.unfilterRow(row, prev, stride, bpp = 3, filterType = filters[y], hasPrev = y > 0))
				System.arraycopy(row, 0, actual, y * stride, stride)
				prev = row
			}
			assertContentEquals(expected, actual, "Mismatch for bpp=3 with firstFilter=$firstFilter")
		}
	}
}
