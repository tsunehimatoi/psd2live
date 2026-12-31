package io.github.psd2live.render

import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** One cached rectangular slice packed inside a shared [SkiaShelfAtlas] page. */
class SkiaShelfSlice internal constructor(
	val image: Image,
	val srcLeft: Float,
	val srcTop: Float,
	val srcWidth: Float,
	val srcHeight: Float,
	val generation: Long,
) {
	val srcRect: Rect = Rect.makeXYWH(srcLeft, srcTop, srcWidth, srcHeight)
}

/**
 * Multi-page shared Skia GPU shelf atlas for UI tracks, pads, and fixed-height tree row strips.
 *
 * Design invariants:
 * - Packs variable-width / bucketed-height items into shared `2048x1024` GPU `Surface` pages so Skia Ganesh
 *   batches dozens of tracks/rows from one GPU texture instead of allocating per-row FBOs.
 * - Uses two-phase batching (`ensureBaked` then `flushSnapshots`) so multiple misses in the same frame take at
 *   most one `makeImageSnapshot()` per dirty page (zero per-row Copy-On-Write copies).
 * - Replaces old snapshots through a `RETIRE_DELAY_TURNS` queue while the owning `DirectContext` is alive, and
 *   hands all GPU surfaces/images to [DeadContextRetainer] when closed after context teardown.
 */
class SkiaShelfAtlas(
	private val pageWidth: Int = DEFAULT_PAGE_WIDTH,
	private val pageHeight: Int = DEFAULT_PAGE_HEIGHT,
	private val maxPages: Int = DEFAULT_MAX_PAGES,
	private val heightBucketPx: Int = DEFAULT_HEIGHT_BUCKET_PX,
	private val paddingPx: Int = DEFAULT_PADDING_PX,
) {
	private class Shelf(
		val y: Int,
		val height: Int,
		var cursorX: Int = 0,
	)

	private class AtlasPage(
		val surface: Surface,
		var lastUsedTurn: Long,
	) {
		val shelves = ArrayList<Shelf>(16)
		val keys = ArrayList<Any>(64)
		var nextShelfY: Int = 0
		var snapshot: Image? = null
		var snapshotVersion: Long = 0L
		var dirty: Boolean = false
		var generation: Long = 0L

		fun resetShelves() {
			shelves.clear()
			keys.clear()
			nextShelfY = 0
			dirty = true
		}
	}

	private class Entry(
		val key: Any,
		val page: AtlasPage,
		val x: Int,
		val y: Int,
		val w: Int,
		val h: Int,
		val requiredVersion: Long,
		var slice: SkiaShelfSlice? = null,
	)

	private class RetiredImage(val image: Image, val retireAtTurn: Long)

	private val pages = ArrayList<AtlasPage>(2)
	private val entries = HashMap<Any, Entry>(128)
	private val retired = ArrayDeque<RetiredImage>()
	private var boundContext: DirectContext? = null
	private var turnCounter = 0L
	private var lastFrameId = Long.MIN_VALUE
	private var generationCounter = 0L
	private var closed = false

	private val clearPaint = Paint().apply {
		blendMode = BlendMode.CLEAR
		isAntiAlias = false
	}

	val bakeCount = AtomicLong(0L)
	val hitCount = AtomicLong(0L)
	val pageAllocationCount = AtomicLong(0L)
	val evictionCount = AtomicLong(0L)
	val snapshotCount = AtomicLong(0L)

	/** Begins a render turn at most once per [frameId], preventing multiple callers in one frame from advancing retirement. */
	fun beginFrame(skia: DirectContext?, frameId: Long) {
		if (frameId != lastFrameId) {
			lastFrameId = frameId
			beginTurn(skia)
		}
	}

	/** Begins a render turn on [skia], reclaiming retired snapshots and resetting if the context changed. */
	fun beginTurn(skia: DirectContext?) {
		if (closed) return
		if (skia != null && boundContext != null && boundContext !== skia) {
			releaseAll(releaseGpuResources = false)
		}
		if (skia != null) boundContext = skia
		turnCounter++
		reclaimRetired(releaseGpuResources = skia != null && !skia.isClosed)
	}

	/** O(1) lookup of a previously baked and flushed slice; returns null if missing or not yet snapshotted. */
	fun peek(key: Any): SkiaShelfSlice? {
		if (closed) return null
		val entry = entries[key] ?: return null
		entry.page.lastUsedTurn = turnCounter
		if (entry.page.snapshotVersion < entry.requiredVersion) return null
		val img = entry.page.snapshot ?: return null
		if (img.isClosed) return null
		val cached = entry.slice
		if (cached != null && cached.image === img && cached.generation == entry.page.generation) {
			hitCount.incrementAndGet()
			return cached
		}
		val fresh = SkiaShelfSlice(
			image = img,
			srcLeft = entry.x.toFloat(),
			srcTop = entry.y.toFloat(),
			srcWidth = entry.w.toFloat(),
			srcHeight = entry.h.toFloat(),
			generation = entry.page.generation,
		)
		entry.slice = fresh
		hitCount.incrementAndGet()
		return fresh
	}

	/**
	 * Ensures [key] is baked into an atlas page without taking a snapshot yet.
	 * Call [flushSnapshots] once after baking all misses for the frame, then retrieve slices via [peek].
	 * Returns true if the entry is present in the atlas (already cached or freshly baked).
	 */
	fun ensureBaked(
		skia: DirectContext?,
		key: Any,
		widthPx: Int,
		heightPx: Int,
		draw: (Canvas) -> Unit,
	): Boolean {
		if (closed || widthPx <= 0 || heightPx <= 0) return false
		val paddedW = widthPx + paddingPx
		val paddedH = alignBucket(heightPx + paddingPx)
		if (paddedW > pageWidth || paddedH > pageHeight) return false

		if (skia != null && boundContext != null && boundContext !== skia) {
			releaseAll(releaseGpuResources = false)
		}
		if (skia != null) boundContext = skia

		val existing = entries[key]
		if (existing != null && existing.w == widthPx && existing.h == heightPx) {
			existing.page.lastUsedTurn = turnCounter
			return true
		}
		if (existing != null) {
			entries.remove(key)
		}

		val placement = allocateSlot(skia, paddedW, paddedH) ?: return false
		val (page, x, y) = placement
		val canvas = page.surface.canvas
		val saveCount = canvas.save()
		try {
			canvas.clipRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), widthPx.toFloat(), heightPx.toFloat()), false)
			canvas.drawRect(Rect.makeXYWH(x.toFloat(), y.toFloat(), widthPx.toFloat(), heightPx.toFloat()), clearPaint)
			canvas.translate(x.toFloat(), y.toFloat())
			draw(canvas)
		} finally {
			canvas.restoreToCount(saveCount)
		}
		page.dirty = true
		page.lastUsedTurn = turnCounter
		page.keys.add(key)
		entries[key] = Entry(
			key = key,
			page = page,
			x = x,
			y = y,
			w = widthPx,
			h = heightPx,
			requiredVersion = page.snapshotVersion + 1L,
		)
		bakeCount.incrementAndGet()
		return true
	}

	/** Takes at most one [Surface.makeImageSnapshot] per dirty page, retiring superseded snapshots safely. */
	fun flushSnapshots() {
		if (closed) return
		for (i in pages.indices) {
			val page = pages[i]
			if (!page.dirty) continue
			page.dirty = false
			val nextSnap = runCatching { page.surface.makeImageSnapshot() }.getOrNull()
			if (nextSnap != null) {
				page.snapshot?.let { old ->
					retired.addLast(RetiredImage(old, turnCounter + RETIRE_DELAY_TURNS))
				}
				page.snapshot = nextSnap
				page.snapshotVersion++
				page.generation = ++generationCounter
				snapshotCount.incrementAndGet()
			}
		}
	}

	/** Convenience single-item lookup/bake; prefers [peek] and flushes only on cache miss. */
	fun getOrBake(
		skia: DirectContext?,
		key: Any,
		widthPx: Int,
		heightPx: Int,
		draw: (Canvas) -> Unit,
	): SkiaShelfSlice? {
		peek(key)?.let { return it }
		if (!ensureBaked(skia, key, widthPx, heightPx, draw)) return null
		flushSnapshots()
		return peek(key)
	}

	/** Removes a single entry from lookup (the backing shelf space is reclaimed on page eviction). */
	fun invalidate(key: Any) {
		entries.remove(key)
	}

	/** Removes all entries matching [predicate]. */
	fun invalidateIf(predicate: (Any) -> Boolean) {
		val it = entries.entries.iterator()
		while (it.hasNext()) {
			if (predicate(it.next().key)) it.remove()
		}
	}

	/** Clears all entries while keeping allocated GPU page surfaces warm for reuse (zero FBO churn). */
	fun clearEntries() {
		entries.clear()
		for (i in pages.indices) {
			val page = pages[i]
			page.resetShelves()
			page.surface.canvas.clear(0)
			page.snapshot?.let { old ->
				retired.addLast(RetiredImage(old, turnCounter + RETIRE_DELAY_TURNS))
			}
			page.snapshot = null
			page.dirty = false
		}
	}

	fun pageCountForTest(): Int = pages.size

	fun entryCountForTest(): Int = entries.size

	fun retiredCountForTest(): Int = retired.size

	/**
	 * Disposes all GPU pages and snapshots. When [releaseGpuResources] is false (dead GL/D3D12 context),
	 * retains GPU wrappers in [DeadContextRetainer] instead of invoking `.close()`.
	 */
	fun close(releaseGpuResources: Boolean) {
		if (closed) return
		closed = true
		releaseAll(releaseGpuResources)
		runCatching { clearPaint.close() }
	}

	private fun alignBucket(h: Int): Int {
		val step = heightBucketPx.coerceAtLeast(1)
		return ((h + step - 1) / step) * step
	}

	private data class Placement(val page: AtlasPage, val x: Int, val y: Int)

	private fun allocateSlot(skia: DirectContext?, paddedW: Int, paddedH: Int): Placement? {
		// 1. Try existing shelves on existing pages (best-fit height bucket).
		for (pIdx in pages.indices) {
			val page = pages[pIdx]
			tryPlaceOnPage(page, paddedW, paddedH)?.let { return it }
		}
		// 2. Allocate a new page if under budget.
		if (pages.size < maxPages) {
			val surface = allocateSurface(skia) ?: return null
			val page = AtlasPage(surface, turnCounter)
			pages.add(page)
			pageAllocationCount.incrementAndGet()
			return tryPlaceOnPage(page, paddedW, paddedH)
		}
		// 3. Evict least-recently-used page and reuse its already-allocated GPU surface (zero FBO churn).
		var lruPage = pages[0]
		for (i in 1 until pages.size) {
			if (pages[i].lastUsedTurn < lruPage.lastUsedTurn) lruPage = pages[i]
		}
		evictPage(lruPage)
		return tryPlaceOnPage(lruPage, paddedW, paddedH)
	}

	private fun tryPlaceOnPage(page: AtlasPage, paddedW: Int, paddedH: Int): Placement? {
		// Prefer exact bucket height match first, then slight slack (<= 8px).
		var bestShelf: Shelf? = null
		var bestWaste = Int.MAX_VALUE
		for (i in page.shelves.indices) {
			val s = page.shelves[i]
			if (s.height >= paddedH && s.cursorX + paddedW <= pageWidth) {
				val waste = s.height - paddedH
				if (waste <= heightBucketPx && waste < bestWaste) {
					bestShelf = s
					bestWaste = waste
					if (waste == 0) break
				}
			}
		}
		if (bestShelf != null) {
			val x = bestShelf.cursorX
			bestShelf.cursorX += paddedW
			return Placement(page, x, bestShelf.y)
		}
		// Open a new shelf if vertical room remains.
		if (page.nextShelfY + paddedH <= pageHeight) {
			val shelf = Shelf(y = page.nextShelfY, height = paddedH, cursorX = paddedW)
			page.nextShelfY += paddedH
			page.shelves.add(shelf)
			return Placement(page, 0, shelf.y)
		}
		return null
	}

	private fun evictPage(page: AtlasPage) {
		for (i in page.keys.indices) {
			val k = page.keys[i]
			val existing = entries[k]
			if (existing != null && existing.page === page) {
				entries.remove(k)
			}
		}
		page.snapshot?.let { old ->
			retired.addLast(RetiredImage(old, turnCounter + RETIRE_DELAY_TURNS))
		}
		page.snapshot = null
		page.resetShelves()
		page.surface.canvas.clear(0)
		page.lastUsedTurn = turnCounter
		evictionCount.incrementAndGet()
	}

	private fun allocateSurface(skia: DirectContext?): Surface? {
		val info = ImageInfo(pageWidth, pageHeight, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.sRGB)
		return if (skia != null && !skia.isClosed) {
			runCatching { Surface.makeRenderTarget(skia, false, info) }.getOrNull()
		} else {
			runCatching { Surface.makeRaster(info) }.getOrNull()
		}
	}

	private fun reclaimRetired(releaseGpuResources: Boolean) {
		while (retired.isNotEmpty() && retired.first().retireAtTurn <= turnCounter) {
			val item = retired.removeFirst()
			if (releaseGpuResources) {
				runCatching { item.image.close() }
			} else {
				DeadContextRetainer.retain(item.image)
			}
		}
	}

	private fun releaseAll(releaseGpuResources: Boolean) {
		entries.clear()
		while (retired.isNotEmpty()) {
			val item = retired.removeFirst()
			if (releaseGpuResources) {
				runCatching { item.image.close() }
			} else {
				DeadContextRetainer.retain(item.image)
			}
		}
		for (i in pages.indices) {
			val page = pages[i]
			if (releaseGpuResources) {
				runCatching { page.snapshot?.close() }
				runCatching { page.surface.close() }
			} else {
				DeadContextRetainer.retain(page.snapshot)
				DeadContextRetainer.retain(page.surface)
			}
			page.snapshot = null
		}
		pages.clear()
		boundContext = null
	}

	companion object {
		const val DEFAULT_PAGE_WIDTH = 2048
		const val DEFAULT_PAGE_HEIGHT = 1024
		const val DEFAULT_MAX_PAGES = 4
		const val DEFAULT_HEIGHT_BUCKET_PX = 8
		const val DEFAULT_PADDING_PX = 2
		const val RETIRE_DELAY_TURNS = 4
	}
}

/**
 * Window-scoped registry of named [SkiaShelfAtlas] instances bound to [WindowGpu] disposal so GPU surfaces are
 * always torn down safely while the owning context is current or retained via [DeadContextRetainer].
 */
object SkiaShelfAtlasRegistry {
	private class WindowAtlases {
		val map = HashMap<String, SkiaShelfAtlas>(4)
		@Volatile var snapshot: Array<SkiaShelfAtlas> = emptyArray()
	}

	private val lock = Any()
	private val perWindow = WeakHashMap<WindowGpu, WindowAtlases>()
	private val softwareFallback = HashMap<String, SkiaShelfAtlas>()

	fun forWindow(
		gpu: WindowGpu?,
		namespace: String,
		pageWidth: Int = SkiaShelfAtlas.DEFAULT_PAGE_WIDTH,
		pageHeight: Int = SkiaShelfAtlas.DEFAULT_PAGE_HEIGHT,
		maxPages: Int = SkiaShelfAtlas.DEFAULT_MAX_PAGES,
	): SkiaShelfAtlas = synchronized(lock) {
		if (gpu == null) {
			return@synchronized softwareFallback.getOrPut(namespace) {
				SkiaShelfAtlas(pageWidth = pageWidth, pageHeight = pageHeight, maxPages = maxPages)
			}
		}
		val bucket = perWindow.getOrPut(gpu) {
			val created = WindowAtlases()
			gpu.registerPictureHolder { releaseGpuResources ->
				val toClose = synchronized(lock) {
					perWindow.remove(gpu)?.map?.values?.toList().orEmpty()
				}
				for (atlas in toClose) {
					runCatching { atlas.close(releaseGpuResources) }
				}
			}
			created
		}
		val existing = bucket.map[namespace]
		if (existing != null) return@synchronized existing
		val created = SkiaShelfAtlas(pageWidth = pageWidth, pageHeight = pageHeight, maxPages = maxPages)
		bucket.map[namespace] = created
		bucket.snapshot = bucket.map.values.toTypedArray()
		created
	}

	/** Advances render-turn retirement for every atlas on [gpu], even when incremental-dirty panels are idle. */
	internal fun beginRenderTurn(gpu: WindowGpu, skia: DirectContext?, frameId: Long) {
		val atlases = synchronized(lock) { perWindow[gpu]?.snapshot } ?: return
		for (i in atlases.indices) {
			atlases[i].beginFrame(skia, frameId)
		}
	}

	/** Flushes all deferred dirty page snapshots once at the end of a render turn (zero per-widget COW clones). */
	internal fun flushDirtySnapshots(gpu: WindowGpu) {
		val atlases = synchronized(lock) { perWindow[gpu]?.snapshot } ?: return
		for (i in atlases.indices) {
			atlases[i].flushSnapshots()
		}
	}

	internal fun clearSoftwareForTest() = synchronized(lock) {
		softwareFallback.values.forEach { it.close(releaseGpuResources = true) }
		softwareFallback.clear()
	}
}
