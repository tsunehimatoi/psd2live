package io.github.psd2live.ui.imgui

import io.github.psd2live.ui.imgui.kit.PropertyGrid
import io.github.psd2live.ui.imgui.kit.PropertyGridColumns
import io.github.psd2live.ui.imgui.kit.UiMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PropertyGridTest {

	@Test
	fun `clamps left label width between 84dp and 144dp and keeps three vertical alignment lines`() {
		val m = UiMetrics(dpiScale = 1.25f)
		// Narrow panel: 180 * 0.36 = 64.8 -> clamped up to min 84dp (= 105px)
		val narrow = PropertyGridColumns.compute(rowLeftPx = 20.4f, availWidthPx = 180, metrics = m)
		assertEquals(m.px(84f), narrow.labelWidthPx)
		assertEquals(20f, narrow.rowLeftPx)
		assertEquals(20f + narrow.labelWidthPx + narrow.gapPx, narrow.controlLeftPx)
		assertEquals(200f, narrow.rowRightPx)
		assertEquals(narrow.rowRightPx, narrow.controlLeftPx + narrow.controlWidthPx + narrow.adornmentsWidthPx)

		// Wide panel: 600 * 0.36 = 216 -> clamped down to max 144dp (= 180px)
		val wide = PropertyGridColumns.compute(rowLeftPx = 20.4f, availWidthPx = 600, metrics = m, rightAdornmentsWidthPx = 24)
		assertEquals(m.px(144f), wide.labelWidthPx)
		assertEquals(wide.rowRightPx, wide.controlLeftPx + wide.controlWidthPx + wide.adornmentsWidthPx)

		// Mid panel: 360 * 0.36 = 129.6 -> 130px (between min 105px and max 180px)
		val mid = PropertyGridColumns.compute(rowLeftPx = 20f, availWidthPx = 360, metrics = m)
		assertEquals(130, mid.labelWidthPx)
	}

	@Test
	fun `truncates overflowing label with ellipsis while preserving full-fit labels`() {
		val measure: (String) -> Float = { it.length * 7f }
		val fit = PropertyGrid.truncateLabel("Opacity", 100f, measure)
		assertFalse(fit.wasTruncated)
		assertEquals("Opacity", fit.displayText)

		val clipped = PropertyGrid.truncateLabel("VeryLongInspectorPropertyName", 70f, measure)
		assertTrue(clipped.wasTruncated)
		assertTrue(clipped.displayText.endsWith("..."))
		assertTrue(measure(clipped.displayText) <= 70f)
	}
}
