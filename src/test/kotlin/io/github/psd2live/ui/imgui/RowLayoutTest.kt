package io.github.psd2live.ui.imgui

import io.github.psd2live.ui.imgui.kit.RowGeometry
import io.github.psd2live.ui.imgui.kit.RowHeight
import io.github.psd2live.ui.imgui.kit.UiMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RowLayoutTest {

	@Test
	fun `standard row heights and centered children share exact centerY across DPI scales`() {
		assertEquals(22f, RowHeight.COMPACT.dp)
		assertEquals(26f, RowHeight.STANDARD.dp)
		assertEquals(28f, RowHeight.TOOLBAR.dp)

		for (dpi in listOf(1.0f, 1.25f, 1.5f, 2.0f)) {
			val m = UiMetrics(dpiScale = dpi)
			for (rowHeight in RowHeight.entries) {
				val geom = RowGeometry.compute(rowTopPx = 100f, rowHeight = rowHeight, metrics = m, textHeightPx = 13f * dpi)
				assertEquals(m.pxAtLeast1(rowHeight.dp), geom.heightPx)
				assertEquals(m.pxAtLeast1(14f), geom.iconSizePx)
				assertEquals(geom.heightPx, geom.buttonSizePx)

				// Every child's vertical midpoint must sit within 0.5px of row centerY
				val iconMid = geom.iconTopPx + geom.iconSizePx * 0.5f
				val btnMid = geom.buttonTopPx + geom.buttonSizePx * 0.5f
				val ctrlMid = geom.controlTopPx + geom.controlHeightPx * 0.5f
				assertTrue(kotlin.math.abs(iconMid - geom.centerY) <= 0.5f)
				assertTrue(kotlin.math.abs(btnMid - geom.centerY) <= 0.5f)
				assertTrue(kotlin.math.abs(ctrlMid - geom.centerY) <= 0.5f)
			}
		}
	}
}
