/** Verifies PageBitmaskGrid free-spot search against exhaustive scanning on dense and sparse pages. */
package io.github.psd2live.core.atlas

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PageBitmaskGridTest {
	/** The cells of a mask or a page, `[row][column]`. */
	private class Cells(val width: Int, val height: Int, set: (Int, Int) -> Boolean) {
		val rows = Array(height) { y -> BooleanArray(width) { x -> set(x, y) } }

		fun mask(): IslandMask {
			val wordsPerRow = (width + 63) / 64
			val words = LongArray(height * wordsPerRow)
			for (y in 0 until height) for (x in 0 until width) {
				if (rows[y][x]) words[y * wordsPerRow + x / 64] = words[y * wordsPerRow + x / 64] or (1L shl (x % 64))
			}
			// Densest rows first, much as IslandMaskBuilder orders them.
			val order = (0 until height).filter { y -> rows[y].any { it } }.sortedByDescending { y -> rows[y].count { it } }
			return IslandMask(
				corePixelW = width, corePixelH = height, coreCellsW = width, coreCellsH = height, marginCells = 0,
				maskCellsW = width, maskCellsH = height, wordsPerRow = wordsPerRow, words = words,
				checkOrder = order.toIntArray(), occupiedCells = rows.sumOf { row -> row.count { it } },
				localPockets = emptyList(), rotationDeg = 0f, scaleX = 1f, scaleY = 1f,
			)
		}

		fun overlaps(mask: Cells, cx: Int, cy: Int): Boolean =
			mask.rows.indices.any { y -> (0 until mask.width).any { x -> mask.rows[y][x] && rows[cy + y][cx + x] } }
	}

	private fun randomCells(random: Random): Cells {
		val width = if (random.nextInt(4) == 0) random.nextInt(60, 150) else random.nextInt(1, 40)
		val height = random.nextInt(1, 24)
		val wall = random.nextInt(1, 6)
		val density = random.nextDouble(0.2, 0.9)
		val gap = random.nextInt(2, 9)
		val cells = when (random.nextInt(4)) {
			0 -> Cells(width, height) { _, _ -> true }
			1 -> Cells(width, height) { x, y -> x < wall || y < wall || x >= width - wall || y >= height - wall }
			2 -> Cells(width, height) { x, _ -> x % gap != 0 }
			else -> Cells(width, height) { _, _ -> random.nextDouble() < density }
		}
		return if (cells.rows.any { row -> row.any { it } }) cells else Cells(width, height) { _, _ -> true }
	}

	private fun firstFree(page: Cells, cells: Cells, minCx: Int, maxCx: Int, minCy: Int, maxCy: Int): Pair<Int, Int>? {
		for (cy in minCy..minOf(maxCy, page.height - cells.height)) {
			for (cx in minCx..minOf(maxCx, page.width - cells.width)) {
				if (!page.overlaps(cells, cx, cy)) return cx to cy
			}
		}
		return null
	}

	@Test
	fun firstFreeSpotMatchesAnExhaustiveSearch() {
		var found = 0
		var full = 0
		for (seed in 0 until 60) {
			val random = Random(seed)
			val cols = random.nextInt(150, 280)
			val rows = random.nextInt(24, 90)
			val page = Cells(cols, rows) { _, _ -> false }
			val grid = PageBitmaskGrid(cols, rows)
			repeat(24) { step ->
				val cells = randomCells(random)
				val mask = cells.mask()
				val minCx = if (step % 3 == 0) random.nextInt(0, cols / 2) else 0
				val maxCx = if (step % 3 == 0) minCx + random.nextInt(0, cols / 2) else cols - cells.width
				val minCy = if (step % 3 == 0) random.nextInt(0, rows / 2) else 0
				val maxCy = if (step % 3 == 0) minCy + random.nextInt(0, rows / 2) else rows - cells.height
				val expected = firstFree(page, cells, minCx, maxCx, minCy, maxCy)
				val spot = grid.findFirstFreeInRegion(mask, minCx, maxCx, minCy, maxCy)
				assertEquals(expected, spot?.let { (it ushr 16) to (it and 0xFFFF) }, "seed $seed, step $step")

				if (expected == null) {
					full++
				} else {
					found++
					val (cx, cy) = expected
					grid.stamp(mask, cx, cy)
					for (y in 0 until cells.height) for (x in 0 until cells.width) {
						if (cells.rows[y][x]) page.rows[cy + y][cx + x] = true
					}
				}
			}
		}
		assertTrue(found > 300 && full > 100, "Both outcomes need coverage: $found found, $full full")
	}

	/** On crowded pages a jump that is too long rarely passes a free spot, so this one leaves plenty of them. */
	@Test
	fun jumpsNeverPassAFreeSpotOnSparsePages() {
		for (seed in 0 until 3000) {
			val random = Random(seed)
			val cols = if (seed % 2 == 0) 64 * random.nextInt(1, 5) else random.nextInt(40, 300)
			val rows = random.nextInt(1, 3)
			val page = Cells(cols, rows) { _, _ -> random.nextInt(40) == 0 }
			val grid = PageBitmaskGrid(cols, rows)
			grid.stamp(page.mask(), 0, 0)

			// Runs of cells, some longer than a word, with short gaps.
			val width = random.nextInt(1, minOf(cols, 200) + 1)
			val height = random.nextInt(1, rows + 1)
			val filled = Array(height) { BooleanArray(width) }
			for (row in filled) {
				var x = random.nextInt(0, 4)
				while (x < width) {
					val end = x + random.nextInt(1, if (random.nextBoolean()) 6 else 140)
					while (x < minOf(end, width)) row[x++] = true
					x = end + random.nextInt(1, 40)
				}
			}
			filled[0][0] = true
			val cells = Cells(width, height) { x, y -> filled[y][x] }

			val minCx = if (random.nextBoolean()) 0 else random.nextInt(0, cols)
			val spot = grid.findFirstFreeInRegion(cells.mask(), minCx, cols - width, 0, rows - height)
			val expected = firstFree(page, cells, minCx, cols - width, 0, rows - height)
			assertEquals(expected, spot?.let { (it ushr 16) to (it and 0xFFFF) }, "seed $seed")
		}
	}
}
