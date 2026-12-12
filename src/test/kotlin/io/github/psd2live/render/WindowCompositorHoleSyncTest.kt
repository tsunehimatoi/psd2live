package io.github.psd2live.render

import io.github.psd2live.ui.utils.WindowsWindowChrome
import org.jetbrains.skiko.SkiaLayer
import org.jetbrains.skiko.SkikoRenderDelegate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WindowCompositorHoleSyncTest {
	private fun newCompositor(): WindowCompositor {
		val contextField = assertNotNull(SkikoInternals.contextHandlerContextField)
		val layer = SkiaLayer()
		val redrawer = Any()
		val gpu = WindowGpu(layer, redrawer, GlBinding.Wgl(1L, redrawer, null, layer), Any(), contextField)
		return WindowCompositor(gpu, SkikoRenderDelegate { _, _, _, _ -> })
	}

	@Test
	fun showInvalidatesOnNewOrMovedHoleAndStaysCleanInSteadyState() {
		val compositor = newCompositor()
		assertTrue(compositor.consumeInvalidationForTest())

		val viewA = CompositedView(10f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewA)
		assertTrue(compositor.consumeInvalidationForTest(), "Adding a new hole must invalidate cached picture")
		assertSame(viewA, compositor.viewForTest("hole:a"))

		// Same instance re-registered during Compose draw: no invalidation.
		compositor.show("hole:a", viewA)
		assertFalse(compositor.consumeInvalidationForTest(), "Re-showing identical instance must not invalidate")

		// Identical geometry replacement view (e.g. non-geometry update): no invalidation.
		val viewSameGeom = CompositedView(10f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewSameGeom)
		assertFalse(compositor.consumeInvalidationForTest(), "Unchanged hole bounds must not invalidate")

		// Moved or resized hole: must invalidate so BlendMode.Clear cutout updates.
		val viewMoved = CompositedView(14f, 20f, 120f, 80f) { _, _ -> }
		compositor.show("hole:a", viewMoved)
		assertTrue(compositor.consumeInvalidationForTest(), "Moved hole bounds must invalidate cached picture")
		assertSame(viewMoved, compositor.viewForTest("hole:a"))
	}

	@Test
	fun identityCheckedHidePreservesReplacementAndInvalidatesWhenRemoved() {
		val compositor = newCompositor()
		compositor.consumeInvalidationForTest()

		val first = CompositedView(10f, 20f, 100f, 60f) { _, _ -> }
		val replacement = CompositedView(10f, 20f, 100f, 60f) { _, _ -> }

		compositor.show("hole:id", first)
		compositor.consumeInvalidationForTest()

		// Simulate replacement mounting before old holder disposes.
		compositor.show("hole:id", replacement)
		assertFalse(compositor.consumeInvalidationForTest())

		// Old holder disposes with `expected = first`: must NOT remove `replacement` or invalidate.
		compositor.hide("hole:id", first)
		assertSame(replacement, compositor.viewForTest("hole:id"))
		assertFalse(compositor.consumeInvalidationForTest())

		// Matching holder disposes with `expected = replacement`: must remove and invalidate.
		compositor.hide("hole:id", replacement)
		assertNull(compositor.viewForTest("hole:id"))
		assertTrue(compositor.consumeInvalidationForTest(), "Removing active hole must invalidate stale picture cutout")

		// Repeating hide is a no-op.
		compositor.hide("hole:id", replacement)
		assertFalse(compositor.consumeInvalidationForTest())
	}

	@Test
	fun zOrderKeepsLayerMembersContiguousAndPaintsHigherOrderPopupsLast() {
		val compositor = newCompositor()
		// Even with lexicographically earlier IDs ("aaa:..."), order = 5 / 10 must sort after base tier 0.
		compositor.show("params:z", CompositedView(0f, 0f, 10f, 10f, order = 0, layer = null) { _, _ -> })
		compositor.show("aaa:popup", CompositedView(0f, 0f, 10f, 10f, order = 10, layer = null) { _, _ -> })
		compositor.show("bbb:pill", CompositedView(0f, 0f, 10f, 10f, order = 5, layer = null) { _, _ -> })
		compositor.show("canvas/art", CompositedView(0f, 0f, 10f, 10f, order = 0, layer = "canvas") { _, _ -> })
		compositor.show("canvas/bg", CompositedView(0f, 0f, 10f, 10f, order = -1, layer = "canvas") { _, _ -> })
		compositor.show("canvas/overlay", CompositedView(0f, 0f, 10f, 10f, order = 1, layer = "canvas") { _, _ -> })

		assertEquals(
			listOf("canvas/bg", "canvas/art", "canvas/overlay", "params:z", "bbb:pill", "aaa:popup"),
			compositor.sortedViewIdsForTest(),
		)
	}

	@Test
	fun windowsColorRefSwapsRgbToBgrAndStripsAlpha() {
		assertEquals(0x00221F1E, WindowsWindowChrome.toColorRef(0xFF1E1F22.toInt()))
		assertEquals(0x00FFFFFF, WindowsWindowChrome.toColorRef(0x80FFFFFF.toInt()))
		assertEquals(0x00332211, WindowsWindowChrome.toColorRef(0xFF112233.toInt()))
	}
}
