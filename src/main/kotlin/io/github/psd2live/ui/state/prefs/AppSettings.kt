/** Global user preferences, display scaling, theme, graphics, keymap, and recent-file persistence. */
package io.github.psd2live.ui.state

import io.github.psd2live.ui.theme.CustomTheme
import io.github.psd2live.ui.theme.ThemeCatalog
import io.github.psd2live.ui.theme.ThemeCodec
import io.github.psd2live.util.AppPreferences
import io.github.psd2live.util.runBestEffort
import java.awt.GraphicsEnvironment
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.prefs.Preferences

/**
 * Global user preferences and display scaling configuration.
 * Persisted using standard Java Preferences API.
 */
object AppSettings {
	private const val PREFS_NODE_NAME = "io.github.psd2live.settings"
	private const val KEY_UI_SCALE = "ui_scale"
	private const val KEY_FONT_SCALE = "font_scale"
	private const val KEY_CUSTOM_SCALE_SET = "has_custom_ui_scale"
	private const val KEY_DARK_THEME = "dark_theme"

	private val preferences by lazy {
		AppPreferences.userRoot().node(PREFS_NODE_NAME)
	}

	/** The window's windowed size in dp, the one every other mode returns to; 1280 x 820 the first time. */
	val windowWidth: Float get() = runCatching { preferences.getFloat("window_width", 1280f) }.getOrDefault(1280f).let { if (it.isFinite()) it.coerceIn(640f, 8192f) else 1280f }
	val windowHeight: Float get() = runCatching { preferences.getFloat("window_height", 820f) }.getOrDefault(820f).let { if (it.isFinite()) it.coerceIn(400f, 8192f) else 820f }

	fun rememberWindowSize(width: Float, height: Float) {
		if (!width.isFinite() || !height.isFinite()) return
		runBestEffort("AppSettings.rememberWindowSize") {
			preferences.putFloat("window_width", width); preferences.putFloat("window_height", height)
			preferences.flush()
		}
	}

	/** A stored mode by name; before modes, only whether the window was maximized was kept. */
	internal fun windowModeOf(stored: String?, legacyMaximized: Boolean): WindowMode =
		WindowMode.entries.firstOrNull { it.name == stored } ?: if (legacyMaximized) WindowMode.MAXIMIZED else WindowMode.WINDOWED

	private fun storedWindowMode(key: String): WindowMode? =
		runCatching { preferences.get(key, null) }.getOrNull()?.let { name -> WindowMode.entries.firstOrNull { it.name == name } }

	private val legacyMaximized: Boolean get() = runCatching { preferences.getBoolean("window_maximized", false) }.getOrDefault(false)

	private val windowModeState = kotlinx.coroutines.flow.MutableStateFlow(
		windowModeOf(runCatching { preferences.get("window_mode", null) }.getOrNull(), legacyMaximized))

	/** The main window's mode; the window follows it as it changes, and opens in it next time. */
	val windowModeFlow: kotlinx.coroutines.flow.StateFlow<WindowMode> get() = windowModeState

	var windowMode: WindowMode
		get() = windowModeState.value
		set(value) {
			windowModeState.value = value
			runBestEffort("AppSettings.setWindowMode") {
				preferences.put("window_mode", value.name)
				if (value != WindowMode.FULLSCREEN) preferences.put("window_restore_mode", value.name)
			}
		}

	/** The windowed or maximized mode last used, which leaving full screen returns to. */
	val restoreMode: WindowMode
		get() = storedWindowMode("window_restore_mode")?.takeIf { it != WindowMode.FULLSCREEN } ?: windowModeOf(null, legacyMaximized)

	/** Full screen, or back out of it. */
	fun toggleFullscreen() {
		windowMode = if (windowMode == WindowMode.FULLSCREEN) restoreMode else WindowMode.FULLSCREEN
	}

	/** The title bar's maximize button: windowed and maximized swap; from full screen, back to where it came from. */
	fun toggleMaximized() {
		windowMode = when (windowMode) {
			WindowMode.WINDOWED -> WindowMode.MAXIMIZED
			WindowMode.MAXIMIZED -> WindowMode.WINDOWED
			else -> restoreMode
		}
	}

	internal fun workspaceTabLayoutOf(stored: String?): WorkspaceTabLayout =
		WorkspaceTabLayout.entries.firstOrNull { it.name == stored } ?: WorkspaceTabLayout.LEFT

	private val workspaceTabLayoutState = kotlinx.coroutines.flow.MutableStateFlow(
		workspaceTabLayoutOf(runCatching { preferences.get("workspace_tab_layout", null) }.getOrNull()),
	)

	/** Where the workspace tabs sit: collapsible left vertical rail by default, or top horizontal strip. */
	val workspaceTabLayoutFlow: kotlinx.coroutines.flow.StateFlow<WorkspaceTabLayout> get() = workspaceTabLayoutState

	var workspaceTabLayout: WorkspaceTabLayout
		get() = workspaceTabLayoutState.value
		set(value) {
			workspaceTabLayoutState.value = value
			runBestEffort("AppSettings.setWorkspaceTabLayout") {
				preferences.put("workspace_tab_layout", value.name)
				preferences.flush()
			}
		}

	private val workspaceTabRailExpandedState = kotlinx.coroutines.flow.MutableStateFlow(
		runCatching { preferences.getBoolean("workspace_tab_rail_expanded", true) }.getOrDefault(true),
	)

	/** Whether the left vertical workspace tab rail is expanded (labels visible) or collapsed to icons. */
	val workspaceTabRailExpandedFlow: kotlinx.coroutines.flow.StateFlow<Boolean> get() = workspaceTabRailExpandedState

	var workspaceTabRailExpanded: Boolean
		get() = workspaceTabRailExpandedState.value
		set(value) {
			workspaceTabRailExpandedState.value = value
			runBestEffort("AppSettings.setWorkspaceTabRailExpanded") {
				preferences.putBoolean("workspace_tab_rail_expanded", value)
				preferences.flush()
			}
		}

	/** Wide enough for names like "Angle X" or "Eye L Open"; 40 dp cut nearly every name to its first word. */
	const val DEFAULT_PARAMETER_NAME_WIDTH = 96f

	@Volatile
	private var cachedParameterNameWidth: Float? = null

	/** Panel dimensions are in dp; like colour dragging, writes sync asynchronously. */
	var parameterNameWidth: Float
		get() {
			cachedParameterNameWidth?.let { return it }
			val loaded = runCatching { preferences.getFloat("parameter_name_width", DEFAULT_PARAMETER_NAME_WIDTH) }
				.getOrDefault(DEFAULT_PARAMETER_NAME_WIDTH)
				.let { if (it.isFinite()) it.coerceIn(24f, 240f) else DEFAULT_PARAMETER_NAME_WIDTH }
			cachedParameterNameWidth = loaded
			return loaded
		}
		set(value) {
			if (!value.isFinite()) return
			val clamped = value.coerceIn(24f, 240f)
			if (cachedParameterNameWidth == clamped) return
			cachedParameterNameWidth = clamped
			runBestEffort("AppSettings.setParameterNameWidth") { preferences.putFloat("parameter_name_width", clamped) }
		}

	private const val KEY_CLEARTYPE_WINDOW_AA_MIGRATED = "window_aa_cleartype_v1"

	private fun migrateLegacyWindowAntialiasingOnce(prefs: Preferences) {
		runBestEffort("AppSettings.migrateLegacyWindowAntialiasingOnce") {
			if (!prefs.getBoolean(KEY_CLEARTYPE_WINDOW_AA_MIGRATED, false)) {
				prefs.putBoolean(KEY_CLEARTYPE_WINDOW_AA_MIGRATED, true)
				if (prefs.get("antialiasing_samples", null) == "4") {
					prefs.put("antialiasing_samples", "0")
				}
				prefs.flush()
			}
		}
	}

	private val graphicsState = kotlinx.coroutines.flow.MutableStateFlow(runCatching {
		migrateLegacyWindowAntialiasingOnce(preferences)
		io.github.psd2live.render.GraphicsOptions.stored { key -> preferences.get(key, null) }
	}.getOrDefault(io.github.psd2live.render.GraphicsOptions()))

	/** How the window and canvases draw; what waits for the next start is said in [io.github.psd2live.render.GraphicsOptions]. */
	val graphicsFlow: kotlinx.coroutines.flow.StateFlow<io.github.psd2live.render.GraphicsOptions> get() = graphicsState

	/**
	 * Persisted graphics options on disk before any session-only [GraphicsStartupRecovery] fallback.
	 * When startup recovery lowers `renderPath`/`windowCache` for this session, editing an unrelated
	 * field (e.g. `performanceOverlay` or `frameRateLimit`) must not permanently overwrite the user's
	 * stored `renderPath`/`windowCache` unless the user explicitly changed them.
	 */
	@Volatile private var recoveryPersistedBaseline: io.github.psd2live.render.GraphicsOptions? = null
	@Volatile private var recoverySessionSnapshot: io.github.psd2live.render.GraphicsOptions? = null

	var graphics: io.github.psd2live.render.GraphicsOptions
		get() = graphicsState.value
		set(value) {
			val previous = graphicsState.value
			graphicsState.value = value
			softwareCanvasState.value = value.renderPath != io.github.psd2live.render.RenderPath.GPU
			previewFrameRateState.value = value.frameRateLimit.fps
			io.github.psd2live.render.GraphicsSettings.update(value)
			val toPersist = computePersistedGraphicsOptions(value)
			runBestEffort("AppSettings.setGraphics") { for ((key, stored) in toPersist.toStored()) preferences.put(key, stored) }
			// Windows keeps the card per program in its own settings; written now, read when PSD2Live next starts.
			if (value.gpu != previous.gpu && io.github.psd2live.render.GraphicsSettings.isWindows) {
				Thread({ io.github.psd2live.render.GraphicsDevices.applyWindowsPreference(value.gpu) }, "psd2live-gpu-preference").apply { isDaemon = true }.start()
			}
		}

	private fun computePersistedGraphicsOptions(
		value: io.github.psd2live.render.GraphicsOptions,
	): io.github.psd2live.render.GraphicsOptions {
		val baseline = recoveryPersistedBaseline ?: return value
		val sessionSnap = recoverySessionSnapshot ?: return value
		var merged = value
		if (value.renderPath == sessionSnap.renderPath && baseline.renderPath != sessionSnap.renderPath) {
			merged = merged.copy(renderPath = baseline.renderPath)
		}
		if (value.windowCache == sessionSnap.windowCache && baseline.windowCache != sessionSnap.windowCache) {
			merged = merged.copy(windowCache = baseline.windowCache)
		}
		if (merged == value) {
			// User explicitly changed all recovery-overridden fields; clear the session-only overlay.
			recoveryPersistedBaseline = null
			recoverySessionSnapshot = null
		} else {
			recoveryPersistedBaseline = merged
		}
		return merged
	}

	private val softwareCanvasState = kotlinx.coroutines.flow.MutableStateFlow(graphicsState.value.renderPath != io.github.psd2live.render.RenderPath.GPU)

	/** The editing canvas paints in software instead of on its GPU renderer ([graphics]' render path). */
	val softwareCanvasFlow: kotlinx.coroutines.flow.StateFlow<Boolean> get() = softwareCanvasState

	val softwareCanvas: Boolean get() = softwareCanvasState.value

	private val previewBackendState = kotlinx.coroutines.flow.MutableStateFlow(
		runCatching { io.github.psd2live.core.PreviewBackend.valueOf(preferences.get("preview_backend", "P2LRT")) }
			.getOrDefault(io.github.psd2live.core.PreviewBackend.P2LRT),
	)

	/** The runtime the preview canvases draw with; p2lrt by default, or Cubism when the official SDK is installed and chosen. */
	var previewBackend: io.github.psd2live.core.PreviewBackend
		get() = previewBackendState.value
		set(value) {
			previewBackendState.value = value
			runBestEffort("AppSettings.setPreviewBackend") { preferences.put("preview_backend", value.name) }
		}

	private val previewAdvancedState = kotlinx.coroutines.flow.MutableStateFlow(
		runCatching { preferences.getBoolean("preview_advanced", false) }.getOrDefault(false),
	)

	/** The p2lrt runtime's advanced mode in the preview: skinning along arcs, exact links, live simulation. */
	val previewAdvancedFlow: kotlinx.coroutines.flow.StateFlow<Boolean> get() = previewAdvancedState

	var previewAdvanced: Boolean
		get() = previewAdvancedState.value
		set(value) {
			previewAdvancedState.value = value
			runBestEffort("AppSettings.setPreviewAdvanced") { preferences.putBoolean("preview_advanced", value) }
		}

	private val canvasRailState = kotlinx.coroutines.flow.MutableStateFlow(
		runCatching { preferences.get("canvas_rail", null)?.let(CanvasRailEntry::parse) }.getOrNull() ?: CanvasRailEntry.Defaults,
	)

	/** The display toggles pinned to the canvas's display rail; the View menu carries all of them. */
	val canvasRailFlow: kotlinx.coroutines.flow.StateFlow<Set<CanvasRailEntry>> get() = canvasRailState

	var canvasRail: Set<CanvasRailEntry>
		get() = canvasRailState.value
		set(value) {
			canvasRailState.value = value
			runBestEffort("AppSettings.setCanvasRail") { preferences.put("canvas_rail", CanvasRailEntry.encode(value)) }
		}

	/** The preview frame rates offered; 0 follows the display. */
	val previewFrameRates = io.github.psd2live.render.FrameRateLimit.entries.map { it.fps }

	private val previewFrameRateState = kotlinx.coroutines.flow.MutableStateFlow(graphicsState.value.frameRateLimit.fps)

	/** The preview's frame rate cap; 0 (the default) renders on every display refresh. Part of [graphics]. */
	val previewFrameRateFlow: kotlinx.coroutines.flow.StateFlow<Int> get() = previewFrameRateState

	var previewFrameRate: Int
		get() = previewFrameRateState.value
		set(value) {
			graphics = graphics.copy(frameRateLimit = io.github.psd2live.render.FrameRateLimit.ofFps(value))
		}

	/** Whether edits in the simulation panel bake again as they commit; off by default, as a bake takes seconds. */
	var simulationAutoBake: Boolean
		get() = runCatching { preferences.getBoolean("simulation_auto_bake", false) }.getOrDefault(false)
		set(value) {
			runBestEffort("AppSettings.setSimulationAutoBake") { preferences.putBoolean("simulation_auto_bake", value) }
		}

	private val iconBitmapCacheState = kotlinx.coroutines.flow.MutableStateFlow(
		runCatching { preferences.getBoolean("icon_bitmap_cache", false) }.getOrDefault(false),
	)

	/** Whether vector [GridIcon]s rasterize into cached bitmaps; off by default so icons render directly as sharp vectors. */
	val iconBitmapCacheFlow: kotlinx.coroutines.flow.StateFlow<Boolean> get() = iconBitmapCacheState

	var iconBitmapCache: Boolean
		get() = iconBitmapCacheState.value
		set(value) {
			iconBitmapCacheState.value = value
			runBestEffort("AppSettings.setIconBitmapCache") { preferences.putBoolean("icon_bitmap_cache", value) }
		}

	private val parameterPadHeightKeyCache = ConcurrentHashMap<String, String>()
	private val parameterPadHeightCache = ConcurrentHashMap<String, Float>()

	private fun parameterPadHeightKey(horizontalId: String, verticalId: String): String {
		val pair = "${horizontalId.length}:$horizontalId$verticalId"
		return parameterPadHeightKeyCache.computeIfAbsent(pair) {
			val digest = MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
			val hex = CharArray(digest.size * 2)
			val digits = "0123456789abcdef"
			for (i in digest.indices) {
				val v = digest[i].toInt() and 0xFF
				hex[i * 2] = digits[v ushr 4]
				hex[i * 2 + 1] = digits[v and 0x0F]
			}
			"param_pad_h_" + String(hex)
		}
	}

	fun parameterPadHeight(horizontalId: String, verticalId: String): Float {
		val key = parameterPadHeightKey(horizontalId, verticalId)
		return parameterPadHeightCache.computeIfAbsent(key) { prefKey ->
			runCatching { preferences.getFloat(prefKey, 84f) }
				.getOrDefault(84f)
				.let { if (it.isFinite()) it.coerceIn(64f, 320f) else 84f }
		}
	}

	fun setParameterPadHeight(horizontalId: String, verticalId: String, height: Float) {
		if (!height.isFinite()) return
		val clamped = height.coerceIn(64f, 320f)
		val key = parameterPadHeightKey(horizontalId, verticalId)
		if (parameterPadHeightCache.put(key, clamped) == clamped) return
		runBestEffort("AppSettings.setParameterPadHeight") { preferences.putFloat(key, clamped) }
	}

	private val parameterRingModeKeyCache = ConcurrentHashMap<String, String>()
	private val parameterRingModeCache = ConcurrentHashMap<String, Boolean>()
	private val parameterRingHeightKeyCache = ConcurrentHashMap<String, String>()
	private val parameterRingHeightCache = ConcurrentHashMap<String, Float>()

	private fun parameterRingPrefKey(prefix: String, cache: ConcurrentHashMap<String, String>, parameterId: String): String =
		cache.computeIfAbsent(parameterId) {
			val digest = MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8))
			val hex = CharArray(digest.size * 2)
			val digits = "0123456789abcdef"
			for (i in digest.indices) {
				val v = digest[i].toInt() and 0xFF
				hex[i * 2] = digits[v ushr 4]
				hex[i * 2 + 1] = digits[v and 0x0F]
			}
			prefix + String(hex, 0, 24)
		}

	fun parameterRingMode(parameterId: String): Boolean {
		val key = parameterRingPrefKey("param_ring_mode_", parameterRingModeKeyCache, parameterId)
		return parameterRingModeCache.computeIfAbsent(key) { prefKey ->
			runCatching { preferences.getBoolean(prefKey, false) }.getOrDefault(false)
		}
	}

	fun setParameterRingMode(parameterId: String, ring: Boolean) {
		val key = parameterRingPrefKey("param_ring_mode_", parameterRingModeKeyCache, parameterId)
		if (parameterRingModeCache.put(key, ring) == ring) return
		runBestEffort("AppSettings.setParameterRingMode") { preferences.putBoolean(key, ring) }
	}

	fun parameterRingHeight(parameterId: String): Float {
		val key = parameterRingPrefKey("param_ring_h_", parameterRingHeightKeyCache, parameterId)
		return parameterRingHeightCache.computeIfAbsent(key) { prefKey ->
			runCatching { preferences.getFloat(prefKey, 86f) }
				.getOrDefault(86f)
				.let { if (it.isFinite()) it.coerceIn(64f, 220f) else 86f }
		}
	}

	fun setParameterRingHeight(parameterId: String, height: Float) {
		if (!height.isFinite()) return
		val clamped = height.coerceIn(64f, 220f)
		val key = parameterRingPrefKey("param_ring_h_", parameterRingHeightKeyCache, parameterId)
		if (parameterRingHeightCache.put(key, clamped) == clamped) return
		runBestEffort("AppSettings.setParameterRingHeight") { preferences.putFloat(key, clamped) }
	}

	data class DisplayMetrics(
		val physicalWidth: Int,
		val physicalHeight: Int,
		val systemScalePercent: Int,
		val recommendedScale: Float,
	)

	var hasCustomUiScale: Boolean
		get() = runCatching { preferences.getBoolean(KEY_CUSTOM_SCALE_SET, false) }.getOrDefault(false)
		private set(value) {
			runBestEffort("AppSettings.setHasCustomUiScale") { preferences.putBoolean(KEY_CUSTOM_SCALE_SET, value) }
		}

	var uiScale: Float
		get() {
			val saved = runCatching {
				if (hasCustomUiScale) preferences.getFloat(KEY_UI_SCALE, -1f) else -1f
			}.getOrDefault(-1f)
			return if (saved in 0.5f..4.0f) saved else detectOptimalScale()
		}
		set(value) {
			val clamped = value.coerceIn(0.75f, 3.0f)
			hasCustomUiScale = true
			runBestEffort("AppSettings.setUiScale") {
				preferences.putFloat(KEY_UI_SCALE, clamped)
				preferences.flush()
			}
		}

	var fontScale: Float
		get() {
			val saved = runCatching { preferences.getFloat(KEY_FONT_SCALE, 1.0f) }.getOrDefault(1.0f)
			return saved.coerceIn(0.85f, 1.5f)
		}
		set(value) {
			val clamped = value.coerceIn(0.85f, 1.5f)
			runBestEffort("AppSettings.setFontScale") {
				preferences.putFloat(KEY_FONT_SCALE, clamped)
				preferences.flush()
			}
		}

	// ---------------------------------------------------------------------------------------
	// Colour theme
	//
	// Each custom theme lives under its own key: a Preferences value is capped at 8 KiB, which a
	// list of fully overridden themes would outgrow.
	// ---------------------------------------------------------------------------------------

	private const val KEY_THEME_ID = "theme_id"
	private const val KEY_THEME_LAST_DARK = "theme_last_dark"
	private const val KEY_THEME_LAST_LIGHT = "theme_last_light"
	private const val KEY_THEME_CUSTOM_ORDER = "theme_custom_order"
	private const val THEME_CUSTOM_PREFIX = "theme_custom_"

	/**
	 * The selected theme. Before themes existed only [KEY_DARK_THEME] was stored, so a missing id
	 * falls back to whichever of the two built-ins that flag named.
	 */
	var themeId: String
		get() = runCatching {
			preferences.get(KEY_THEME_ID, null)
				?: if (preferences.getBoolean(KEY_DARK_THEME, true)) ThemeCatalog.DARK_ID else ThemeCatalog.LIGHT_ID
		}.getOrDefault(ThemeCatalog.DARK_ID)
		set(value) {
			runBestEffort("AppSettings.setThemeId") {
				preferences.put(KEY_THEME_ID, value)
				preferences.remove(KEY_DARK_THEME)
				preferences.flush()
			}
		}

	/** The theme the title-bar toggle switches to for [dark]: the one last used on that side. */
	fun lastThemeId(dark: Boolean): String {
		val fallback = if (dark) ThemeCatalog.DARK_ID else ThemeCatalog.LIGHT_ID
		return runCatching {
			preferences.get(if (dark) KEY_THEME_LAST_DARK else KEY_THEME_LAST_LIGHT, fallback)
		}.getOrDefault(fallback)
	}

	fun rememberLastThemeId(dark: Boolean, id: String) {
		runBestEffort("AppSettings.rememberLastThemeId") {
			preferences.put(if (dark) KEY_THEME_LAST_DARK else KEY_THEME_LAST_LIGHT, id)
			preferences.flush()
		}
	}

	fun customThemes(): List<CustomTheme> = runCatching {
		val order = preferences.get(KEY_THEME_CUSTOM_ORDER, "").split(',').filter { it.isNotBlank() }
		order.mapNotNull { id ->
			preferences.get(THEME_CUSTOM_PREFIX + id, null)?.let { ThemeCodec.decode(it, id) }
		}
	}.getOrDefault(emptyList())

	fun saveCustomThemes(themes: List<CustomTheme>) {
		runBestEffort("AppSettings.saveCustomThemes") {
			val keep = themes.map { THEME_CUSTOM_PREFIX + it.id }.toSet()
			preferences.keys()
				.filter { it.startsWith(THEME_CUSTOM_PREFIX) && it != KEY_THEME_CUSTOM_ORDER && it !in keep }
				.forEach { preferences.remove(it) }
			for (theme in themes) preferences.put(THEME_CUSTOM_PREFIX + theme.id, ThemeCodec.encode(theme))
			preferences.put(KEY_THEME_CUSTOM_ORDER, themes.joinToString(",") { it.id })
			preferences.flush()
		}
	}

	private val graphicsStartupRecovery by lazy { io.github.psd2live.render.GraphicsStartupRecovery(preferences) }
	@Volatile private var pendingGraphicsRecoveryNotice: io.github.psd2live.render.GraphicsStartupRecovery.Step = io.github.psd2live.render.GraphicsStartupRecovery.Step.NONE

	fun beginGraphicsStartupSession(): io.github.psd2live.render.GraphicsOptions {
		val current = graphicsState.value
		val outcome = runCatching { graphicsStartupRecovery.begin() }.getOrElse {
			io.github.psd2live.render.GraphicsStartupRecovery.Outcome(current, io.github.psd2live.render.GraphicsStartupRecovery.Step.NONE)
		}
		pendingGraphicsRecoveryNotice = outcome.step
		if (outcome.options != current) {
			recoveryPersistedBaseline = current
			recoverySessionSnapshot = outcome.options
			graphicsState.value = outcome.options
			softwareCanvasState.value = outcome.options.renderPath != io.github.psd2live.render.RenderPath.GPU
			previewFrameRateState.value = outcome.options.frameRateLimit.fps
		} else {
			recoveryPersistedBaseline = null
			recoverySessionSnapshot = null
		}
		if (outcome.step != io.github.psd2live.render.GraphicsStartupRecovery.Step.NONE) {
			System.err.println("Previous graphics startup did not complete; switched to safe mode (${outcome.step}: ${outcome.options.renderPath}).")
		}
		return outcome.options
	}

	fun consumeGraphicsRecoveryNotice(): io.github.psd2live.render.GraphicsStartupRecovery.Step {
		val step = pendingGraphicsRecoveryNotice
		pendingGraphicsRecoveryNotice = io.github.psd2live.render.GraphicsStartupRecovery.Step.NONE
		return step
	}

	fun finishGraphicsStartupSession() {
		runBestEffort("AppSettings.finishGraphicsStartupSession") { graphicsStartupRecovery.finish() }
	}

	private val canvasBackgroundRecovery by lazy { CanvasBackgroundRecovery(preferences) }

	fun beginCanvasBackgroundSession() {
		runBestEffort("AppSettings.beginCanvasBackgroundSession") { canvasBackgroundRecovery.begin() }
	}

	fun finishCanvasBackgroundSession() {
		runBestEffort("AppSettings.finishCanvasBackgroundSession") { canvasBackgroundRecovery.finish() }
	}
	private const val KEY_CANVAS_BG_SOLID = "canvas_bg_solid"
	private const val KEY_CANVAS_BG_CHECKER_LIGHT = "canvas_bg_checker_light"
	private const val KEY_CANVAS_BG_CHECKER_DARK = "canvas_bg_checker_dark"
	private const val KEY_CANVAS_BG_CHECKER_SIZE = "canvas_bg_checker_size"

	/**
	 * Colours are stored as 0xRRGGBB, with -1 for "follow the theme". Desktop is only saved after
	 * normal GUI shutdown; entering it first flushes a recovery marker before window replacement.
	 */
	var canvasBackground: CanvasBackground
		get() = runCatching {
			fun color(key: String) = preferences.getInt(key, -1).takeIf { it in 0..0xFFFFFF }
			CanvasBackground(
				kind = canvasBackgroundRecovery.kind,
				solidColor = color(KEY_CANVAS_BG_SOLID),
				checkerLight = color(KEY_CANVAS_BG_CHECKER_LIGHT),
				checkerDark = color(KEY_CANVAS_BG_CHECKER_DARK),
				checkerSize = preferences.getInt(KEY_CANVAS_BG_CHECKER_SIZE, CanvasBackground.DEFAULT_CHECKER_SIZE)
					.coerceIn(4, 128),
			)
		}.getOrDefault(CanvasBackground())
		set(value) {
			runBestEffort("AppSettings.setCanvasBackgroundKind") { canvasBackgroundRecovery.select(value.kind) }
			runBestEffort("AppSettings.setCanvasBackground") {
				preferences.putInt(KEY_CANVAS_BG_SOLID, value.solidColor ?: -1)
				preferences.putInt(KEY_CANVAS_BG_CHECKER_LIGHT, value.checkerLight ?: -1)
				preferences.putInt(KEY_CANVAS_BG_CHECKER_DARK, value.checkerDark ?: -1)
				preferences.putInt(KEY_CANVAS_BG_CHECKER_SIZE, value.checkerSize)
			}
		}

	private const val KEY_RECENT_FILES = "recent_files"
	private const val KEY_HISTORY_COMPACTION_ENABLED = "history_compaction_enabled"
	private const val KEY_HISTORY_STEP_THRESHOLD = "history_step_threshold"
	private const val KEY_HISTORY_SIZE_THRESHOLD_MB = "history_size_threshold_mb"
	private const val KEY_HISTORY_HOT_KEEP_STEPS = "history_hot_keep_steps"
	private const val KEY_HISTORY_REFLOG_RETENTION_DAYS = "history_reflog_retention_days"
	private const val KEY_HISTORY_PERSIST_FULL_ON_SAVE = "history.persistFullHistoryOnSave"

	private val historyCompactionState = kotlinx.coroutines.flow.MutableStateFlow(readHistoryCompaction())

	private fun readHistoryCompaction(): HistoryCompactionPreferences = runCatching {
		HistoryCompactionPreferences(
			historyCompactionEnabled = preferences.getBoolean(KEY_HISTORY_COMPACTION_ENABLED, true),
			historyStepThreshold = preferences.getInt(KEY_HISTORY_STEP_THRESHOLD, HistoryCompactionPreferences.DEFAULT_STEP_THRESHOLD),
			historySizeThresholdMb = preferences.getInt(KEY_HISTORY_SIZE_THRESHOLD_MB, HistoryCompactionPreferences.DEFAULT_SIZE_THRESHOLD_MB),
			historyHotKeepSteps = preferences.getInt(KEY_HISTORY_HOT_KEEP_STEPS, HistoryCompactionPreferences.DEFAULT_HOT_KEEP_STEPS),
			historyReflogRetentionDays = preferences.getInt(KEY_HISTORY_REFLOG_RETENTION_DAYS, HistoryCompactionPreferences.DEFAULT_REFLOG_RETENTION_DAYS),
			persistFullHistoryOnSave = preferences.getBoolean(KEY_HISTORY_PERSIST_FULL_ON_SAVE, false),
		).normalized()
	}.getOrDefault(HistoryCompactionPreferences())

	/** Thresholds and retention policy for non-blocking history compaction prompts. */
	val historyCompactionFlow: kotlinx.coroutines.flow.StateFlow<HistoryCompactionPreferences> get() = historyCompactionState

	var historyCompaction: HistoryCompactionPreferences
		get() = historyCompactionState.value
		set(value) {
			val normalized = value.normalized()
			historyCompactionState.value = normalized
			runBestEffort("AppSettings.setHistoryCompaction") {
				preferences.putBoolean(KEY_HISTORY_COMPACTION_ENABLED, normalized.historyCompactionEnabled)
				preferences.putInt(KEY_HISTORY_STEP_THRESHOLD, normalized.historyStepThreshold)
				preferences.putInt(KEY_HISTORY_SIZE_THRESHOLD_MB, normalized.historySizeThresholdMb)
				preferences.putInt(KEY_HISTORY_HOT_KEEP_STEPS, normalized.historyHotKeepSteps)
				preferences.putInt(KEY_HISTORY_REFLOG_RETENTION_DAYS, normalized.historyReflogRetentionDays)
				preferences.putBoolean(KEY_HISTORY_PERSIST_FULL_ON_SAVE, normalized.persistFullHistoryOnSave)
				preferences.flush()
			}
		}

	/** Shows the step-by-step import guide when opening a PSD. */
	var showPsdImportGuide: Boolean
		get() = promptEnabled(AppPrompt.PSD_IMPORT_GUIDE)
		set(value) = setPromptEnabled(AppPrompt.PSD_IMPORT_GUIDE, value)

	/** Offers mesh splits after a new PSD or additional layer import. */
	var autoDetectMeshSplitsOnImport: Boolean
		get() = promptEnabled(AppPrompt.MESH_SPLITS_ON_IMPORT)
		set(value) = setPromptEnabled(AppPrompt.MESH_SPLITS_ON_IMPORT, value)

	private const val KEY_PSD_IMPORT_MODE = "psd_import_mode"

	/** How a PSD import builds its initial rig: algorithmic presets or a clean manual model. */
	var psdImportMode: PsdImportMode
		get() = runCatching {
			val stored = preferences.get(KEY_PSD_IMPORT_MODE, null)
			PsdImportMode.entries.firstOrNull { it.name == stored } ?: PsdImportMode.AUTO
		}.getOrDefault(PsdImportMode.AUTO)
		set(value) {
			runBestEffort("AppSettings.setPsdImportMode") {
				preferences.put(KEY_PSD_IMPORT_MODE, value.name)
				preferences.flush()
			}
		}

	private const val KEY_START_CHOICES = "start_choices"

	/** How [page]'s panels were last arranged; the default arrangement the first time. */
	internal fun pageArrangement(page: AppPage): PageArrangement = runCatching {
		val key = "page_${page.name.lowercase()}"
		PageArrangement(
			layoutJson = preferences.get("${key}_layout", null),
			hiddenModules = preferences.get("${key}_hidden", "").split(',').filter { it in page.modules }.toSet(),
		)
	}.getOrDefault(PageArrangement())

	internal fun setPageArrangement(page: AppPage, arrangement: PageArrangement) {
		val key = "page_${page.name.lowercase()}"
		runBestEffort("AppSettings.setPageArrangement") {
			// A preference value holds at most 8 KB; a layout past that is left at its previous arrangement.
			val layout = arrangement.layoutJson
			if (layout == null) preferences.remove("${key}_layout")
			else if (layout.length < java.util.prefs.Preferences.MAX_VALUE_LENGTH) preferences.put("${key}_layout", layout)
			preferences.put("${key}_hidden", arrangement.hiddenModules.joinToString(","))
		}
	}

	private val startPanelSizeCache = ConcurrentHashMap<String, Float>()

	/** The start page's sizes in dp, as last set: the recent PSD strip's tiles and the recent files' cards. */
	internal fun startPanelSize(key: String, default: Float, range: ClosedFloatingPointRange<Float>): Float {
		val cached = startPanelSizeCache[key]
		if (cached != null) return cached.coerceIn(range)
		val loaded = runCatching { preferences.getFloat("start_$key", default) }
			.getOrDefault(default)
			.let { if (it.isFinite()) it.coerceIn(range) else default }
		startPanelSizeCache[key] = loaded
		return loaded
	}

	internal fun setStartPanelSize(key: String, value: Float) {
		if (!value.isFinite()) return
		if (startPanelSizeCache.put(key, value) == value) return
		runBestEffort("AppSettings.setStartPanelSize") { preferences.putFloat("start_$key", value) }
	}

	/** The presets a PSD import applies, as last set on the start page; the default set the first time. */
	internal var startChoices: StartPresetChoices
		get() = StartPresetChoices.decode(runCatching { preferences.get(KEY_START_CHOICES, null) }.getOrNull())
			?: StartQuickPreset.RECOMMENDED.choices
		set(value) {
			runBestEffort("AppSettings.setStartChoices") { preferences.put(KEY_START_CHOICES, value.encode()) }
		}

	fun promptEnabled(prompt: AppPrompt): Boolean =
		runCatching { preferences.getBoolean(prompt.key, true) }.getOrDefault(true)

	fun setPromptEnabled(prompt: AppPrompt, enabled: Boolean) {
		runBestEffort("AppSettings.setPromptEnabled") {
			preferences.putBoolean(prompt.key, enabled)
			preferences.flush()
		}
	}

	/** The prompts the user turned off with "Don't show again". */
	fun mutedPrompts(): Set<AppPrompt> = AppPrompt.entries.filterTo(mutableSetOf()) { !promptEnabled(it) }

	private const val KEY_LOG_COLUMNS = "log_columns"

	/** The log dock's column order, widths and hidden columns, as the dock encodes them; null for the defaults. */
	var logColumns: String?
		get() = runCatching { preferences.get(KEY_LOG_COLUMNS, null) }.getOrNull()
		set(value) {
			runBestEffort("AppSettings.setLogColumns") {
				if (value == null) preferences.remove(KEY_LOG_COLUMNS) else preferences.put(KEY_LOG_COLUMNS, value)
				preferences.flush()
			}
		}

	private const val KEY_HIERARCHY_SORT = "hierarchy_sort"
	private const val KEY_SHOW_HIERARCHY_RELATIONS = "hierarchy_show_relations"
	private const val KEY_SHOW_DRAW_ORDER_RULER = "hierarchy_show_draw_order_ruler"
	private const val KEY_SHOW_DRAW_ORDER_NUMBERS = "hierarchy_show_draw_order_numbers"
	private const val KEY_COMPACT_SINGLE_CHILD_DEFORMERS = "hierarchy_compact_single_child_deformers"

	/** The hierarchy tree's sibling order, as the tree encodes it; null for the model's order. */
	var hierarchySort: String?
		get() = runCatching { preferences.get(KEY_HIERARCHY_SORT, null) }.getOrNull()
		set(value) {
			runBestEffort("AppSettings.setHierarchySort") {
				if (value == null) preferences.remove(KEY_HIERARCHY_SORT) else preferences.put(KEY_HIERARCHY_SORT, value)
				preferences.flush()
			}
		}

	/** Whether the hierarchy tree displays right-side mask/glue/depth-split relation traces. */
	var showHierarchyRelations: Boolean
		get() = runCatching { preferences.getBoolean(KEY_SHOW_HIERARCHY_RELATIONS, true) }.getOrDefault(true)
		set(value) {
			runBestEffort("AppSettings.setShowHierarchyRelations") {
				preferences.putBoolean(KEY_SHOW_HIERARCHY_RELATIONS, value)
				preferences.flush()
			}
		}

	/** Whether the hierarchy tree displays the right-side draw order ruler. */
	var showDrawOrderRuler: Boolean
		get() = runCatching { preferences.getBoolean(KEY_SHOW_DRAW_ORDER_RULER, true) }.getOrDefault(true)
		set(value) {
			runBestEffort("AppSettings.setShowDrawOrderRuler") {
				preferences.putBoolean(KEY_SHOW_DRAW_ORDER_RULER, value)
				preferences.flush()
			}
		}

	/** Whether the hierarchy tree displays draw order numbers beside each drawable's visibility toggle. */
	var showDrawOrderNumbers: Boolean
		get() = runCatching { preferences.getBoolean(KEY_SHOW_DRAW_ORDER_NUMBERS, true) }.getOrDefault(true)
		set(value) {
			runBestEffort("AppSettings.setShowDrawOrderNumbers") {
				preferences.putBoolean(KEY_SHOW_DRAW_ORDER_NUMBERS, value)
				preferences.flush()
			}
		}

	/** Whether single-child deformer chains are compacted onto one row separated by `\`. */
	var compactSingleChildDeformers: Boolean
		get() = runCatching { preferences.getBoolean(KEY_COMPACT_SINGLE_CHILD_DEFORMERS, true) }.getOrDefault(true)
		set(value) {
			runBestEffort("AppSettings.setCompactSingleChildDeformers") {
				preferences.putBoolean(KEY_COMPACT_SINGLE_CHILD_DEFORMERS, value)
				preferences.flush()
			}
		}

	// ---------------------------------------------------------------------------------------
	// Keyboard shortcuts
	//
	// Only the *overrides* are stored, relative to the active preset, so restoring a single action
	// is just removing a key and switching presets cannot inherit a stale customisation.
	// ---------------------------------------------------------------------------------------

	private const val KEYMAP_PREFIX = "keymap_"
	private const val KEY_KEYMAP_VERSION = "${KEYMAP_PREFIX}version"
	private const val KEY_KEYMAP_PRESET = "${KEYMAP_PREFIX}preset"
	private const val KEYMAP_OVERRIDE_PREFIX = "${KEYMAP_PREFIX}override_"

	/** Bump when the override encoding changes; a newer value makes us ignore every override. */
	private const val KEYMAP_VERSION = 1

	/** Written for an action the user deliberately unbound, as opposed to never having touched it. */
	private const val UNBOUND_MARKER = "-"

	internal var keymapPreset: KeymapPreset
		get() = runCatching { KeymapPreset.fromId(preferences.get(KEY_KEYMAP_PRESET, null)) }
			.getOrDefault(KeymapPreset.PHOTOSHOP)
		set(value) {
			runBestEffort("AppSettings.setKeymapPreset") {
				preferences.put(KEY_KEYMAP_PRESET, value.id)
				preferences.flush()
			}
		}

	/**
	 * The user's per-action overrides for the active preset. Corrupt entries, unknown action names
	 * and values written by a newer version are all skipped rather than thrown — a broken preference
	 * store must never keep the app from starting.
	 */
	internal fun keymapOverrides(): Map<ShortcutAction, List<KeyBinding>> {
		return runCatching {
			if (preferences.getInt(KEY_KEYMAP_VERSION, KEYMAP_VERSION) > KEYMAP_VERSION) {
				return emptyMap<ShortcutAction, List<KeyBinding>>()
			}
			val result = mutableMapOf<ShortcutAction, List<KeyBinding>>()
			for (key in preferences.keys()) {
				if (!key.startsWith(KEYMAP_OVERRIDE_PREFIX)) continue
				val name = key.removePrefix(KEYMAP_OVERRIDE_PREFIX)
				val action = ShortcutAction.entries.firstOrNull { it.name == name } ?: continue
				val raw = preferences.get(key, null) ?: continue
				result[action] = parseOverrideList(raw) ?: continue
			}
			result
		}.getOrDefault(emptyMap())
	}

	internal fun putKeymapOverride(action: ShortcutAction, bindings: List<KeyBinding>) {
		runBestEffort("AppSettings.putKeymapOverride") {
			preferences.putInt(KEY_KEYMAP_VERSION, KEYMAP_VERSION)
			preferences.put(
				KEYMAP_OVERRIDE_PREFIX + action.name,
				if (bindings.isEmpty()) UNBOUND_MARKER else bindings.joinToString(";") { it.format() },
			)
			preferences.flush()
		}
	}

	internal fun removeKeymapOverride(action: ShortcutAction) {
		runBestEffort("AppSettings.removeKeymapOverride") {
			preferences.remove(KEYMAP_OVERRIDE_PREFIX + action.name)
			preferences.flush()
		}
	}

	/** Drops the preset and every override, returning the keymap to the shipped defaults. */
	internal fun clearKeymap() {
		runBestEffort("AppSettings.clearKeymap") {
			preferences.keys().filter { it.startsWith(KEYMAP_PREFIX) }.forEach { preferences.remove(it) }
			preferences.flush()
		}
	}

	/** Null when [raw] is malformed — callers then fall back to the preset default for that action. */
	private fun parseOverrideList(raw: String): List<KeyBinding>? {
		if (raw == UNBOUND_MARKER) return emptyList()
		val parts = splitKeyBindingList(raw)
		val parsed = ArrayList<KeyBinding>(parts.size)
		for (part in parts) parsed.add(parseKeyBinding(part) ?: return null)
		return parsed
	}

	fun recentFiles(): List<String> {
		val raw = runCatching { preferences.get(KEY_RECENT_FILES, "") }.getOrDefault("")
		return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
	}

	fun rememberRecentFile(path: String) {
		val normalized = normalizeRecentPath(path) ?: return
		// Missing files stay listed and are hidden where shown (RecentFileProbe): a drive plugged back
		// in brings them back, and checking here would stall the caller on an offline share.
		saveRecentFiles(rememberRecentPaths(recentFiles(), normalized))
	}

	fun clearRecentFiles() = saveRecentFiles(emptyList())

	fun forgetRecentFile(path: String) {
		saveRecentFiles(forgetRecentPath(recentFiles(), normalizeRecentPath(path) ?: path))
	}

	private fun saveRecentFiles(paths: List<String>) {
		runBestEffort("AppSettings.saveRecentFiles") {
			preferences.put(KEY_RECENT_FILES, paths.joinToString("\n"))
			preferences.flush()
		}
	}

	private fun normalizeRecentPath(path: String): String? {
		val trimmed = path.trim()
		if (trimmed.isEmpty() || classifyRecentPath(trimmed) == null) return null
		return runCatching { Path.of(trimmed).toAbsolutePath().normalize().toString() }.getOrDefault(trimmed)
	}

	fun resetToDefaults() {
		hasCustomUiScale = false
		runBestEffort("AppSettings.resetToDefaults") {
			preferences.remove(KEY_UI_SCALE)
			preferences.remove(KEY_FONT_SCALE)
			preferences.remove(KEY_CUSTOM_SCALE_SET)
			preferences.remove(KEY_DARK_THEME)
			// Custom themes are the user's work, not a preference, so a reset only deselects them.
			preferences.remove(KEY_THEME_ID)
			preferences.remove(KEY_THEME_LAST_DARK)
			preferences.remove(KEY_THEME_LAST_LIGHT)
			preferences.remove("icon_bitmap_cache")
			iconBitmapCacheState.value = false
			preferences.remove("workspace_tab_layout")
			workspaceTabLayoutState.value = WorkspaceTabLayout.LEFT
			preferences.remove("workspace_tab_rail_expanded")
			workspaceTabRailExpandedState.value = true
			preferences.remove(KEY_PSD_IMPORT_MODE)
			preferences.remove(KEY_HISTORY_COMPACTION_ENABLED)
			preferences.remove(KEY_HISTORY_STEP_THRESHOLD)
			preferences.remove(KEY_HISTORY_SIZE_THRESHOLD_MB)
			preferences.remove(KEY_HISTORY_HOT_KEEP_STEPS)
			preferences.remove(KEY_HISTORY_REFLOG_RETENTION_DAYS)
			preferences.remove(KEY_HISTORY_PERSIST_FULL_ON_SAVE)
			historyCompactionState.value = HistoryCompactionPreferences()
			// Enumerated by prefix so there is no action-name list to keep up to date.
			preferences.keys().filter { it.startsWith(KEYMAP_PREFIX) }.forEach { preferences.remove(it) }
			preferences.flush()
		}
	}

	fun defaultUiScale(): Float = detectOptimalScale()

	fun detectDisplayMetrics(): DisplayMetrics {
		return runCatching {
			val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
			val device = ge.defaultScreenDevice
			val mode = device.displayMode
			val config = device.defaultConfiguration
			val transform = config.defaultTransform
			val awtScale = transform.scaleX.toFloat().coerceAtLeast(1.0f)
			val w = mode.width
			val h = mode.height
			val systemPercent = (awtScale * 100).toInt()

			val recommended = when {
				awtScale >= 1.5f -> 1.0f
				w >= 3840 && awtScale <= 1.25f -> 1.5f
				w >= 2560 && awtScale <= 1.0f -> 1.25f
				w >= 1920 && awtScale <= 1.0f -> 1.15f
				else -> 1.0f
			}
			DisplayMetrics(
				physicalWidth = w,
				physicalHeight = h,
				systemScalePercent = systemPercent,
				recommendedScale = recommended,
			)
		}.getOrDefault(DisplayMetrics(1920, 1080, 100, 1.0f))
	}

	fun detectOptimalScale(): Float {
		return detectDisplayMetrics().recommendedScale
	}
}

/** How a PSD import creates the initial rig structure. */
enum class PsdImportMode {
	/** Algorithmic auto-generation with presets and physics. */
	AUTO,
	/** Clean manual modeling (EMPTY preset, source layers and base meshes only). */
	MANUAL,
}

/**
 * A prompt the user can turn off from the prompt itself ("Don't show again") and back on in Settings › Prompts.
 * [key] is its preference; [labelKey] names it in Settings, phrased as what is shown when it is on.
 */
enum class AppPrompt(internal val key: String, val labelKey: String, val detailKey: String? = null) {
	/** The step-by-step guide shown when opening a PSD. */
	PSD_IMPORT_GUIDE("show_psd_import_guide", "psdGuide.setting.enabled", "psdGuide.setting.detail"),
	/** The modeling mode selection step at the start of PSD import. */
	PSD_GUIDE_MODE_STEP("show_psd_guide_mode_step", "psdGuide.setting.step.mode", "psdGuide.setting.step.mode.detail"),
	/** The mesh split step in PSD import guide. */
	PSD_GUIDE_STEP_SPLIT("show_psd_guide_step_split", "psdGuide.setting.step.split", null),
	/** The mesh adjustment step in PSD import guide. */
	PSD_GUIDE_STEP_MESH("show_psd_guide_step_mesh", "psdGuide.setting.step.mesh", null),
	/** The layer binding step in PSD import guide. */
	PSD_GUIDE_STEP_BINDING("show_psd_guide_step_binding", "psdGuide.setting.step.binding", null),
	/** The model preset step in PSD import guide. */
	PSD_GUIDE_STEP_PRESET("show_psd_guide_step_preset", "psdGuide.setting.step.preset", null),
	/** The face turn style step in PSD import guide. */
	PSD_GUIDE_STEP_FACE("show_psd_guide_step_face", "psdGuide.setting.step.face", null),
	/** The splits offered after a layer import. */
	MESH_SPLITS_ON_IMPORT("auto_detect_mesh_splits_on_import", "editor.meshSplit.promptOnImport", "editor.meshSplit.promptOnImport.detail"),
	/** The dialog that reports a finished export and offers its folder. */
	EXPORT_SUCCESS("prompt_export_success", "prompt.exportSuccess", null),
}
