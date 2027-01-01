/** Verifies Skia shelf atlas packing, snapshot batching, LRU eviction, dead-context retention, and UiThreadDispatch routing. */
package io.github.psd2live.render

import io.github.psd2live.util.UiThreadDispatch
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class SkiaShelfAtlasAndIncrementalLayerTest {

	@Test
	fun `shelf atlas packs strips, batches snapshots, evicts LRU page without leaking, and respects dead-context retention`() {
		val atlas = SkiaShelfAtlas(pageWidth = 256, pageHeight = 128, maxPages = 2, heightBucketPx = 8, paddingPx = 2)
		val paint = Paint().apply { color = 0xFF336699.toInt() }
		try {
			atlas.beginFrame(skia = null, frameId = 1L)
			// Batch 8 strips of 100x20 into the atlas before taking a single snapshot per dirty page.
			for (i in 0 until 8) {
				assertTrue(atlas.ensureBaked(null, "row:$i", 100, 20) { c ->
					c.drawRect(Rect.makeWH(100f, 20f), paint)
				})
			}
			atlas.flushSnapshots()
			assertEquals(8L, atlas.bakeCount.get())
			assertEquals(1, atlas.pageCountForTest())

			// Cache hits reuse the flushed snapshot with zero additional bakes.
			for (i in 0 until 8) {
				val slice = atlas.peek("row:$i")
				assertNotNull(slice, "Expected cached slice for row:$i")
				assertEquals(100f, slice!!.srcWidth)
				assertEquals(20f, slice.srcHeight)
			}
			assertEquals(8L, atlas.bakeCount.get())
			assertTrue(atlas.hitCount.get() >= 8L)

			// Force overflow across both pages to trigger LRU page eviction while keeping pageCount <= maxPages.
			atlas.beginFrame(skia = null, frameId = 2L)
			for (i in 0 until 40) {
				assertTrue(atlas.ensureBaked(null, "bulk:$i", 120, 28) { c ->
					c.drawRect(Rect.makeWH(120f, 28f), paint)
				})
			}
			atlas.flushSnapshots()
			assertTrue(atlas.pageCountForTest() <= 2)
			assertTrue(atlas.evictionCount.get() > 0L)

			// Advancing past RETIRE_DELAY_TURNS reclaims retired snapshots.
			val retiredBefore = atlas.retiredCountForTest()
			assertTrue(retiredBefore > 0)
			for (f in 3L..10L) {
				atlas.beginFrame(skia = null, frameId = f)
			}
			assertEquals(0, atlas.retiredCountForTest())

			// Dead-context close retains surfaces/snapshots rather than calling .close() on a dead GL context.
			val deadBefore = DeadContextRetainer.sizeForTests()
			atlas.close(releaseGpuResources = false)
			assertTrue(DeadContextRetainer.sizeForTests() > deadBefore)
			assertNull(atlas.peek("bulk:39"))
		} finally {
			atlas.close(releaseGpuResources = true)
			paint.close()
		}
	}

	@Test
	fun `UiThreadDispatch routes to installed host and restores AWT fallback`() {
		val prev = UiThreadDispatch.active()
		val posted = AtomicInteger(0)
		val host = object : UiThreadDispatch.Host {
			override fun isUiThread(): Boolean = true
			override fun post(action: () -> Unit) {
				posted.incrementAndGet()
				action()
			}
		}
		try {
			UiThreadDispatch.install(host)
			assertTrue(UiThreadDispatch.isUiThread())
			var ran = false
			UiThreadDispatch.post { ran = true }
			assertTrue(ran)
			assertEquals(1, posted.get())
		} finally {
			UiThreadDispatch.install(prev)
		}
	}
}
