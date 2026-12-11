package io.github.psd2live.ui.imgui.kit

import imgui.ImGui
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pixel-snapped layout and typography metrics for the ImGui DCC design system.
 *
 * All logical `dp` sizes snap to integer physical pixels via [px] = `round(dp * dpiScale * uiScale)`.
 * 1px hairlines and borders add `+0.5f` via [lineCoord] so strokes sit squarely on pixel centers
 * across 100% / 125% / 150% / 200% DPI scales without blurring.
 *
 * `ImGui.getIO().fontGlobalScale` is strictly held at `1.0f`; font size changes trigger a
 * FreeType atlas rebuild in [FontManager] rather than blurry bitmap scaling.
 */
data class UiMetrics(
	val dpiScale: Float = 1.0f,
	val uiScale: Float = 1.0f,
	val fontScale: Float = 1.0f,
) {
	init {
		require(dpiScale.isFinite() && dpiScale > 0f) { "dpiScale must be > 0, got $dpiScale" }
		require(uiScale.isFinite() && uiScale > 0f) { "uiScale must be > 0, got $uiScale" }
		require(fontScale.isFinite() && fontScale > 0f) { "fontScale must be > 0, got $fontScale" }
	}

	val effectiveScale: Float
		get() = dpiScale * uiScale

	val effectiveFontScale: Float
		get() = dpiScale * fontScale

	/** Snaps a logical `dp` dimension to the nearest integer physical pixel count. */
	fun px(dp: Float): Int = (dp * effectiveScale).roundToInt()

	/** Snaps a logical `dp` dimension to an integer physical pixel coordinate as `Float`. */
	fun pxF(dp: Float): Float = px(dp).toFloat()

	/** Snaps a positive `dp` dimension to at least 1 physical pixel. */
	fun pxAtLeast1(dp: Float): Int = px(dp).coerceAtLeast(1)

	/** Aligns a 1px horizontal/vertical line coordinate to the pixel center (`floor(v) + 0.5f`). */
	fun lineCoord(pixelCoord: Float): Float = floor(pixelCoord) + 0.5f

	/** Snaps a coordinate to an integer physical pixel boundary. */
	fun snap(pixelCoord: Float): Float = floor(pixelCoord + 0.5f)

	/** Computes the crisp baked pixel size for a logical `sp` font size. */
	fun fontPixelSize(sp: Float): Float = (sp * effectiveFontScale).roundToInt().coerceAtLeast(8).toFloat()

	/** Enforces the invariant `io.fontGlobalScale == 1.0f`. */
	fun enforceFontGlobalScale() {
		ImGui.getIO().fontGlobalScale = FONT_GLOBAL_SCALE_INVARIANT
	}

	companion object {
		const val FONT_GLOBAL_SCALE_INVARIANT = 1.0f
	}
}
