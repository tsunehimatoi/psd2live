package io.github.psd2live.ui.imgui.kit

import imgui.ImFont
import imgui.ImFontAtlas
import imgui.ImFontConfig
import imgui.ImFontGlyphRangesBuilder
import imgui.ImGui
import imgui.flag.ImGuiFreeTypeLoaderFlags
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.ui.imgui.platform.HostPlatform
import java.nio.file.Files
import java.nio.file.Path

/** Font selection plan for a specific [AppLanguage] and host OS. */
data class FontPlan(
	val language: AppLanguage,
	val primaryUiFontPath: String?,
	val cjkFallbackFontPath: String?,
	val tabularMonoFontPath: String?,
)

/**
 * FreeType-backed 4-language (`zh`, `en`, `ja`, `ko`) + Tabular Figures font manager.
 *
 * Uses `ImGuiFreeTypeLoaderFlags.LightHinting` so small 11px–14px CJK & Latin glyphs stay crisp.
 * Never scales via `io.fontGlobalScale` (which stays `1.0f`); instead rebuilds the font atlas at
 * exact physical pixel sizes whenever `(language, dpiScale, fontScale)` changes.
 */
class FontManager {

	var bodyFont: ImFont? = null
		private set
	var titleFont: ImFont? = null
		private set
	var captionFont: ImFont? = null
		private set
	var tabularFont: ImFont? = null
		private set
	var tabularSmallFont: ImFont? = null
		private set

	private var builtLanguage: AppLanguage? = null
	private var builtPixelRatio: Float = -1f

	/** Rebuilds the atlas if [language] or [metrics] font scale changed; returns true when rebuilt. */
	fun ensureBuilt(
		language: AppLanguage,
		metrics: UiMetrics,
		onRebuildGlTexture: (() -> Unit)? = null,
	): Boolean {
		metrics.enforceFontGlobalScale()
		val ratio = metrics.effectiveFontScale
		if (builtLanguage == language && builtPixelRatio == ratio && bodyFont != null) {
			return false
		}
		rebuild(language, metrics)
		onRebuildGlTexture?.invoke()
		return true
	}

	/** Unconditionally rebuilds the FreeType font atlas for [language] and [metrics]. */
	fun rebuild(language: AppLanguage, metrics: UiMetrics) {
		metrics.enforceFontGlobalScale()
		val io = ImGui.getIO()
		val atlas = io.fonts
		atlas.clear()
		atlas.setFreeTypeRenderer(true)

		val plan = resolveFontPlan(language)
		val bodyPx = metrics.fontPixelSize(BODY_SP)
		val titlePx = metrics.fontPixelSize(TITLE_SP)
		val captionPx = metrics.fontPixelSize(CAPTION_SP)
		val monoPx = metrics.fontPixelSize(MONO_SP)
		val monoSmallPx = metrics.fontPixelSize(MONO_SMALL_SP)

		val cjkRanges = buildCjkRanges(atlas, language)
		val latinRanges = buildLatinPlusUiSymbolsRanges(atlas)

		bodyFont = addUiFont(atlas, plan, bodyPx, latinRanges, cjkRanges)
		titleFont = addUiFont(atlas, plan, titlePx, latinRanges, cjkRanges)
		captionFont = addUiFont(atlas, plan, captionPx, latinRanges, cjkRanges)
		tabularFont = addTabularMonoFont(atlas, plan, monoPx)
		tabularSmallFont = addTabularMonoFont(atlas, plan, monoSmallPx)

		atlas.build()
		bodyFont?.let { io.setFontDefault(it) }

		builtLanguage = language
		builtPixelRatio = metrics.effectiveFontScale
	}

	private fun addUiFont(
		atlas: ImFontAtlas,
		plan: FontPlan,
		sizePx: Float,
		latinRanges: ShortArray,
		cjkRanges: ShortArray?,
	): ImFont {
		val primaryCfg = ImFontConfig().apply {
			setFontLoaderFlags(ImGuiFreeTypeLoaderFlags.LightHinting)
			setOversampleH(1)
			setOversampleV(1)
			setPixelSnapH(true)
		}
		val font = try {
			val path = plan.primaryUiFontPath
			if (path != null) {
				atlas.addFontFromFileTTF(path, sizePx, primaryCfg, latinRanges)
			} else {
				atlas.addFontDefaultVector(primaryCfg)
			}
		} finally {
			primaryCfg.destroy()
		}

		if (cjkRanges != null && plan.cjkFallbackFontPath != null) {
			val mergeCfg = ImFontConfig().apply {
				setMergeMode(true)
				setFontLoaderFlags(ImGuiFreeTypeLoaderFlags.LightHinting)
				setOversampleH(1)
				setOversampleV(1)
				setPixelSnapH(true)
			}
			try {
				atlas.addFontFromFileTTF(plan.cjkFallbackFontPath, sizePx, mergeCfg, cjkRanges)
			} finally {
				mergeCfg.destroy()
			}
		}
		return font
	}

	private fun addTabularMonoFont(
		atlas: ImFontAtlas,
		plan: FontPlan,
		sizePx: Float,
	): ImFont {
		// Force tabular glyph advance so numeric values never shift horizontally during 120Hz scrubs.
		val tabularAdvance = (sizePx * 0.56f).coerceAtLeast(5f)
		val cfg = ImFontConfig().apply {
			setFontLoaderFlags(ImGuiFreeTypeLoaderFlags.LightHinting)
			setOversampleH(1)
			setOversampleV(1)
			setPixelSnapH(true)
			setGlyphMinAdvanceX(tabularAdvance)
			setGlyphMaxAdvanceX(tabularAdvance)
		}
		val ranges = buildNumericAndAsciiRanges(atlas)
		return try {
			val path = plan.tabularMonoFontPath ?: plan.primaryUiFontPath
			if (path != null) {
				atlas.addFontFromFileTTF(path, sizePx, cfg, ranges)
			} else {
				atlas.addFontDefaultVector(cfg)
			}
		} finally {
			cfg.destroy()
		}
	}

	/** Executes [block] with the dedicated Tabular Figures monospace font pushed. */
	inline fun withTabularFont(small: Boolean = false, block: () -> Unit) {
		val font = if (small) tabularSmallFont ?: tabularFont else tabularFont
		if (font != null) {
			ImGui.pushFont(font, 0f)
			try {
				block()
			} finally {
				ImGui.popFont()
			}
		} else {
			block()
		}
	}

	/** Executes [block] with the title font pushed. */
	inline fun withTitleFont(block: () -> Unit) {
		val font = titleFont
		if (font != null) {
			ImGui.pushFont(font, 0f)
			try {
				block()
			} finally {
				ImGui.popFont()
			}
		} else {
			block()
		}
	}

	companion object {
		const val TITLE_SP = 13.5f
		const val BODY_SP = 12.5f
		const val CAPTION_SP = 11.0f
		const val MONO_SP = 11.5f
		const val MONO_SMALL_SP = 10.0f

		/** Resolves existing OS font paths for [language], keeping lookup deterministic and testable. */
		fun resolveFontPlan(
			language: AppLanguage,
			platform: HostPlatform = HostPlatform.current,
			exists: (String) -> Boolean = { Files.isRegularFile(Path.of(it)) },
		): FontPlan {
			val uiCandidates = when (platform) {
				HostPlatform.WINDOWS -> listOf(
					"C:/Windows/Fonts/segoeui.ttf",
					"C:/Windows/Fonts/arial.ttf",
				)
				HostPlatform.MACOS -> listOf(
					"/System/Library/Fonts/SFNS.ttf",
					"/System/Library/Fonts/Helvetica.ttc",
				)
				HostPlatform.LINUX -> listOf(
					"/usr/share/fonts/truetype/noto/NotoSans-Regular.ttf",
					"/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf",
					"/usr/share/fonts/TTF/DejaVuSans.ttf",
				)
			}

			val cjkCandidates = when (platform) {
				HostPlatform.WINDOWS -> when (language) {
					AppLanguage.CHINESE -> listOf("C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/msyh.ttf", "C:/Windows/Fonts/simhei.ttf")
					AppLanguage.JAPANESE -> listOf("C:/Windows/Fonts/YuGothR.ttc", "C:/Windows/Fonts/meiryo.ttc", "C:/Windows/Fonts/msgothic.ttc")
					AppLanguage.KOREAN -> listOf("C:/Windows/Fonts/malgun.ttf", "C:/Windows/Fonts/gulim.ttc")
					AppLanguage.ENGLISH -> listOf("C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/YuGothR.ttc", "C:/Windows/Fonts/malgun.ttf")
				}
				HostPlatform.MACOS -> when (language) {
					AppLanguage.CHINESE -> listOf("/System/Library/Fonts/PingFang.ttc", "/System/Library/Fonts/STHeiti Light.ttc")
					AppLanguage.JAPANESE -> listOf("/System/Library/Fonts/Hiragino Sans GB.ttc", "/System/Library/Fonts/ヒラギノ角ゴシック W3.ttc")
					AppLanguage.KOREAN -> listOf("/System/Library/Fonts/AppleSDGothicNeo.ttc")
					AppLanguage.ENGLISH -> listOf("/System/Library/Fonts/PingFang.ttc")
				}
				HostPlatform.LINUX -> when (language) {
					AppLanguage.CHINESE -> listOf("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc", "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc")
					AppLanguage.JAPANESE -> listOf("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc", "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc")
					AppLanguage.KOREAN -> listOf("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc", "/usr/share/fonts/noto-cjk/NotoSansCJK-Regular.ttc")
					AppLanguage.ENGLISH -> listOf("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc")
				}
			}

			val monoCandidates = when (platform) {
				HostPlatform.WINDOWS -> listOf(
					"C:/Windows/Fonts/consola.ttf",
					"C:/Windows/Fonts/CascadiaMono.ttf",
					"C:/Windows/Fonts/lucon.ttf",
				)
				HostPlatform.MACOS -> listOf(
					"/System/Library/Fonts/Menlo.ttc",
					"/System/Library/Fonts/Monaco.ttf",
				)
				HostPlatform.LINUX -> listOf(
					"/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
					"/usr/share/fonts/truetype/noto/NotoSansMono-Regular.ttf",
					"/usr/share/fonts/TTF/DejaVuSansMono.ttf",
				)
			}

			val primaryUi = uiCandidates.firstOrNull(exists)
			val cjk = cjkCandidates.firstOrNull(exists)
			val mono = monoCandidates.firstOrNull(exists)
			return FontPlan(
				language = language,
				primaryUiFontPath = primaryUi ?: cjk,
				cjkFallbackFontPath = cjk,
				tabularMonoFontPath = mono,
			)
		}

		/** Selects the targeted CJK glyph subset key for [language] to avoid baking all Unicode upfront. */
		fun glyphSubsetKey(language: AppLanguage): String = when (language) {
			AppLanguage.CHINESE -> "chinese_simplified_common"
			AppLanguage.JAPANESE -> "japanese"
			AppLanguage.KOREAN -> "korean"
			AppLanguage.ENGLISH -> "latin_plus_cjk_names"
		}

		private fun buildLatinPlusUiSymbolsRanges(atlas: ImFontAtlas): ShortArray {
			val builder = ImFontGlyphRangesBuilder()
			builder.addRanges(atlas.glyphRangesDefault)
			builder.addText("…•·×÷±°—–“”‘’→←↑↓⌘⌥⇧⌃")
			return builder.buildRanges()
		}

		private fun buildNumericAndAsciiRanges(atlas: ImFontAtlas): ShortArray {
			val builder = ImFontGlyphRangesBuilder()
			builder.addRanges(atlas.glyphRangesDefault)
			return builder.buildRanges()
		}

		private fun buildCjkRanges(atlas: ImFontAtlas, language: AppLanguage): ShortArray? {
			val builder = ImFontGlyphRangesBuilder()
			when (language) {
				AppLanguage.CHINESE -> builder.addRanges(atlas.glyphRangesChineseSimplifiedCommon)
				AppLanguage.JAPANESE -> builder.addRanges(atlas.glyphRangesJapanese)
				AppLanguage.KOREAN -> builder.addRanges(atlas.glyphRangesKorean)
				AppLanguage.ENGLISH -> {
					// Include language display names ("中文", "日本語", "한국어") so the language switcher renders cleanly
					builder.addText("中文日本語한국어")
				}
			}
			return builder.buildRanges().takeIf { it.size >= 2 }
		}
	}
}
