package io.github.psd2live.ui.imgui

import io.github.psd2live.ui.imgui.kit.UiMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UiMetricsTest {

	@Test
	fun `snaps dp dimensions to integer physical pixels across standard DPI scales`() {
		val scales = listOf(1.0f, 1.25f, 1.5f, 2.0f)
		for (dpi in scales) {
			val m = UiMetrics(dpiScale = dpi, uiScale = 1.0f, fontScale = 1.0f)
			val px = m.px(22f)
			assertEquals(px.toFloat(), m.pxF(22f))
			// 22 * 1.25 = 27.5 -> 28, 22 * 1.5 = 33, 22 * 2.0 = 44
			val expected = kotlin.math.round(22f * dpi).toInt()
			assertEquals(expected, px)
		}
	}

	@Test
	fun `lineCoord snaps 1px hairline strokes to half-pixel centers`() {
		val m = UiMetrics(dpiScale = 1.5f)
		assertEquals(10.5f, m.lineCoord(10.0f))
		assertEquals(10.5f, m.lineCoord(10.9f))
		assertEquals(-1.5f, m.lineCoord(-1.2f))
	}

	@Test
	fun `fontPixelSize scales with dpiScale and fontScale while global scale invariant stays 1`() {
		assertEquals(1.0f, UiMetrics.FONT_GLOBAL_SCALE_INVARIANT)
		val m = UiMetrics(dpiScale = 1.5f, uiScale = 1.0f, fontScale = 1.2f)
		// 12.5 * 1.5 * 1.2 = 22.5 -> 23
		assertEquals(23f, m.fontPixelSize(12.5f))
	}

	@Test
	fun `rejects non-positive scales`() {
		assertFailsWith<IllegalArgumentException> { UiMetrics(dpiScale = 0f) }
		assertFailsWith<IllegalArgumentException> { UiMetrics(uiScale = -1f) }
		assertFailsWith<IllegalArgumentException> { UiMetrics(fontScale = Float.NaN) }
	}
}
