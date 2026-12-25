package io.github.psd2live.core

/**
 * MaxRects packing of rectangles onto square pages: each page keeps its maximal free rectangles, a rectangle
 * goes into the free one a [Heuristic] scores best, on the first page with room. Everything is integer and in
 * a fixed order, so the same inputs always give the same spots.
 */
internal object RectPack {
	enum class Heuristic {
		/** The free rectangle the item leaves the least short-side room in: dense packing. */
		SHORT_SIDE,
		/** The lowest bottom edge, then the leftmost: fills a page from the top. */
		BOTTOM_LEFT,
	}

	/** Free space of one page, as maximal free rectangles stored in flat primitive arrays. */
	class Page(private val side: Int) {
		private var fx = IntArray(32).also { it[0] = 0 }
		private var fy = IntArray(32).also { it[0] = 0 }
		private var fr = IntArray(32).also { it[0] = side }
		private var fb = IntArray(32).also { it[0] = side }
		private var count = 1

		private var nx = IntArray(32)
		private var ny = IntArray(32)
		private var nr = IntArray(32)
		private var nb = IntArray(32)

		private var ax = IntArray(32)
		private var ay = IntArray(32)
		private var ar = IntArray(32)
		private var ab = IntArray(32)
		private var kept = BooleanArray(32)

		/** The lowest bottom edge of anything placed; the page's used height. */
		var bottom = 0
			private set

		/** The best top-left corner for a [width] x [height] rectangle, or null when none is free. */
		fun find(width: Int, height: Int, heuristic: Heuristic): IntArray? {
			var bestX = -1
			var bestY = -1
			var first = Long.MAX_VALUE; var second = Long.MAX_VALUE
			val n = count
			val lx = fx; val ly = fy; val lr = fr; val lb = fb
			if (heuristic == Heuristic.SHORT_SIDE) {
				for (i in 0 until n) {
					val w = lr[i] - lx[i]
					val h = lb[i] - ly[i]
					if (w < width || h < height) continue
					val dx = w - width; val dy = h - height
					val a = (if (dx < dy) dx else dy).toLong()
					val b = (if (dx > dy) dx else dy).toLong()
					val y = ly[i]; val x = lx[i]
					if (a < first || (a == first && (b < second || (b == second && (y < bestY || (y == bestY && x < bestX)))))) {
						bestX = x; bestY = y; first = a; second = b
					}
				}
			} else {
				for (i in 0 until n) {
					val w = lr[i] - lx[i]
					val h = lb[i] - ly[i]
					if (w < width || h < height) continue
					val y = ly[i]; val x = lx[i]
					val a = (y + height).toLong()
					val b = x.toLong()
					if (a < first || (a == first && (b < second || (b == second && (y < bestY || (y == bestY && x < bestX)))))) {
						bestX = x; bestY = y; first = a; second = b
					}
				}
			}
			return if (bestX < 0) null else intArrayOf(bestX, bestY)
		}

		private fun ensureNext(needed: Int) {
			if (needed <= nx.size) return
			var cap = nx.size
			while (cap < needed) cap = cap shl 1
			nx = nx.copyOf(cap); ny = ny.copyOf(cap); nr = nr.copyOf(cap); nb = nb.copyOf(cap)
		}

		private fun ensureAdded(needed: Int) {
			if (needed <= ax.size) return
			var cap = ax.size
			while (cap < needed) cap = cap shl 1
			ax = ax.copyOf(cap); ay = ay.copyOf(cap); ar = ar.copyOf(cap); ab = ab.copyOf(cap)
			kept = BooleanArray(cap)
		}

		/** Marks the rectangle at ([x], [y]) used; the parts of it off the page are ignored. */
		fun occupy(x: Int, y: Int, width: Int, height: Int) {
			val left = maxOf(x, 0); val top = maxOf(y, 0)
			val right = minOf(x + width, side); val down = minOf(y + height, side)
			if (right <= left || down <= top) return
			if (down > bottom) bottom = down
			val n = count
			ensureNext(n + 8)
			val lx = fx; val ly = fy; val lr = fr; val lb = fb
			var nCount = 0
			var aCount = 0
			for (i in 0 until n) {
				val f0 = lx[i]; val f1 = ly[i]; val f2 = lr[i]; val f3 = lb[i]
				if (left >= f2 || right <= f0 || top >= f3 || down <= f1) {
					nx[nCount] = f0; ny[nCount] = f1; nr[nCount] = f2; nb[nCount] = f3
					nCount++
					continue
				}
				if (aCount + 4 > ax.size) ensureAdded(aCount + 4)
				if (left > f0) { ax[aCount] = f0; ay[aCount] = f1; ar[aCount] = left; ab[aCount] = f3; aCount++ }
				if (right < f2) { ax[aCount] = right; ay[aCount] = f1; ar[aCount] = f2; ab[aCount] = f3; aCount++ }
				if (top > f1) { ax[aCount] = f0; ay[aCount] = f1; ar[aCount] = f2; ab[aCount] = top; aCount++ }
				if (down < f3) { ax[aCount] = f0; ay[aCount] = down; ar[aCount] = f2; ab[aCount] = f3; aCount++ }
			}
			// Only the new pieces can be inside another rectangle, or hold an old one; old ones never held each other.
			val kArr = kept
			val lnx = nx; val lny = ny; val lnr = nr; val lnb = nb
			val lax = ax; val lay = ay; val lar = ar; val lab = ab
			var survivorCount = 0
			for (i in 0 until aCount) {
				val x0 = lax[i]; val y0 = lay[i]; val r0 = lar[i]; val b0 = lab[i]
				var ok = true
				for (k in 0 until nCount) {
					if (x0 >= lnx[k] && y0 >= lny[k] && r0 <= lnr[k] && b0 <= lnb[k]) { ok = false; break }
				}
				if (ok) {
					for (j in 0 until aCount) {
						if (j == i) continue
						if (j < i && !kArr[j]) continue
						val x1 = lax[j]; val y1 = lay[j]; val r1 = lar[j]; val b1 = lab[j]
						if (x0 >= x1 && y0 >= y1 && r0 <= r1 && b0 <= b1) {
							val same = x1 >= x0 && y1 >= y0 && r1 <= r0 && b1 <= b0
							if (!same || j < i) { ok = false; break }
						}
					}
				}
				kArr[i] = ok
				if (ok) survivorCount++
			}
			if (survivorCount > 0) {
				// Compact survivors into front of added arrays for fast pruning & copy.
				var s = 0
				for (i in 0 until aCount) {
					if (kArr[i]) {
						if (s != i) { lax[s] = lax[i]; lay[s] = lay[i]; lar[s] = lar[i]; lab[s] = lab[i] }
						s++
					}
				}
				var outN = 0
				for (k in 0 until nCount) {
					val x0 = lnx[k]; val y0 = lny[k]; val r0 = lnr[k]; val b0 = lnb[k]
					var covered = false
					for (j in 0 until s) {
						if (x0 >= lax[j] && y0 >= lay[j] && r0 <= lar[j] && b0 <= lab[j]) { covered = true; break }
					}
					if (!covered) {
						if (outN != k) { lnx[outN] = x0; lny[outN] = y0; lnr[outN] = r0; lnb[outN] = b0 }
						outN++
					}
				}
				ensureNext(outN + s)
				System.arraycopy(ax, 0, nx, outN, s)
				System.arraycopy(ay, 0, ny, outN, s)
				System.arraycopy(ar, 0, nr, outN, s)
				System.arraycopy(ab, 0, nb, outN, s)
				nCount = outN + s
			}
			// Swap next into free buffers.
			val tx = fx; val ty = fy; val tr = fr; val tb = fb
			fx = nx; fy = ny; fr = nr; fb = nb
			nx = tx; ny = ty; nr = tr; nb = tb
			count = nCount
		}
	}

	/** Where [pack] put each rectangle (`page, x, y`, in input order), and the pages it used. */
	class Packed(val spots: Array<IntArray>, val pageCount: Int, val lastBottom: Int)

	/**
	 * Packs [sizes] (`width, height`) in their order onto at most [maxPages] pages of [pageSize], around
	 * [obstacles] (`x, y, width, height` per page). Each goes onto the first page with room. Null when one does not fit.
	 */
	fun pack(sizes: List<IntArray>, pageSize: Int, maxPages: Int, obstacles: Map<Int, List<IntArray>>, heuristic: Heuristic): Packed? {
		val pages = ArrayList<Page>()
		fun page(index: Int) = pages.getOrNull(index) ?: Page(pageSize).also { page ->
			obstacles[index].orEmpty().forEach { page.occupy(it[0], it[1], it[2], it[3]) }
			pages += page
		}
		val fixedPages = (obstacles.keys.maxOrNull() ?: -1) + 1
		val spots = Array(sizes.size) { IntArray(3) }
		for ((i, size) in sizes.withIndex()) {
			if (size[0] > pageSize || size[1] > pageSize) return null
			var index = 0
			while (true) {
				if (index >= maxPages) return null
				val fresh = index >= pages.size && index >= fixedPages
				val at = page(index).find(size[0], size[1], heuristic)
				if (at != null) {
					pages[index].occupy(at[0], at[1], size[0], size[1])
					spots[i][0] = index; spots[i][1] = at[0]; spots[i][2] = at[1]
					break
				}
				if (fresh) return null
				index++
			}
		}
		val used = maxOf(spots.maxOfOrNull { it[0] + 1 } ?: 0, fixedPages, 1)
		return Packed(spots, used, pages.getOrNull(used - 1)?.bottom ?: 0)
	}
}
