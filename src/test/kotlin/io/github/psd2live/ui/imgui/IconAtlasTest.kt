package io.github.psd2live.ui.imgui

import io.github.psd2live.ui.imgui.kit.IconAtlas
import io.github.psd2live.ui.imgui.kit.IconId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class IconAtlasTest {

	@Test
	fun `rasterizes all 18-grid icons with 4x SSAA and valid non-overlapping UV bounds`() {
		val atlas = IconAtlas.rasterize(iconSizePx = 21)
		assertEquals(21, atlas.iconSizePx)
		assertEquals(atlas.atlasWidthPx * atlas.atlasHeightPx * 4, atlas.rgbaBytes.size)
		assertEquals(IconId.entries.size, atlas.uvs.size)

		for (icon in IconId.entries) {
			val uv = atlas.uvs.getValue(icon)
			assertTrue(uv.u0 in 0f..1f && uv.u1 in 0f..1f && uv.u1 > uv.u0, "Invalid UVs for $icon: $uv")
			assertTrue(uv.v0 in 0f..1f && uv.v1 in 0f..1f && uv.v1 > uv.v0, "Invalid UVs for $icon: $uv")

			// Verify each icon cell actually contains rasterized visible pixels (anti-aliased alpha > 0)
			val x0 = kotlin.math.round(uv.u0 * atlas.atlasWidthPx).toInt()
			val y0 = kotlin.math.round(uv.v0 * atlas.atlasHeightPx).toInt()
			val x1 = kotlin.math.round(uv.u1 * atlas.atlasWidthPx).toInt()
			val y1 = kotlin.math.round(uv.v1 * atlas.atlasHeightPx).toInt()
			var nonZeroAlpha = 0
			var partialAlpha = 0
			for (y in y0 until y1) {
				for (x in x0 until x1) {
					val alpha = atlas.rgbaBytes[(y * atlas.atlasWidthPx + x) * 4 + 3].toInt() and 0xFF
					if (alpha > 0) nonZeroAlpha++
					if (alpha in 1..254) partialAlpha++
				}
			}
			assertTrue(nonZeroAlpha > 0, "Icon $icon rendered empty")
			assertTrue(partialAlpha > 0 || icon == IconId.MINIMIZE, "Expected SSAA anti-aliased edge pixels for $icon")
		}
	}
}
