/** Page navigation, help/settings routing, theme customization, and UI preference helpers for [PSD2LiveViewModel]. */
package io.github.psd2live.ui.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.i18n.I18n
import io.github.psd2live.i18n.tr
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import io.github.psd2live.ui.theme.CustomTheme
import io.github.psd2live.ui.theme.ThemeCatalog
import io.github.psd2live.ui.theme.ThemeCodec

/** Shows the start page, on [section] when given. */
internal fun PSD2LiveViewModel.showStartPageImpl(section: StartSection?) {
    section?.let(::setStartSection)
    showPage(AppPage.START)
}

/** Back to the active workspace; the start page folds away, other pages keep their tabs. */
internal fun PSD2LiveViewModel.leaveStartPageImpl() {
    if (activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
    openPages = openPages - AppPage.START
    showWorkspace()
}

/** Opens [page] as a tab and shows it, with [module] brought forward when given. */
internal fun PSD2LiveViewModel.showPageImpl(page: AppPage, module: String?) {
    if (page !in openPages) openPages = AppPage.entries.filter { it in openPages || it == page }
    if (activePage == AppPage.START && startSection == StartSection.SETTINGS && page != AppPage.START) endSettingsPage()
    activePage = page
    if (module != null && module in page.modules) requestedPageModule = module
}

/** Shows the help section on [tab] inside the start hub. */
internal fun PSD2LiveViewModel.showHelp(tab: HelpTab) {
    helpTab = tab
    showStartPage(StartSection.HELP)
}

/** Checks GitHub Releases for a newer version; optionally navigates to Help > About to display the status. */
internal fun PSD2LiveViewModel.checkForUpdatesImpl(openAbout: Boolean) {
    if (openAbout) showHelp(HelpTab.ABOUT)
    if (updateCheckJob?.isActive == true) return
    updateCheckState = UpdateCheckState.Checking
    updateCheckJob = scope.launch {
        updateCheckState = GitHubReleaseChecker.checkLatest()
    }
}

internal fun PSD2LiveViewModel.setHelpTabImpl(tab: HelpTab) {
    helpTab = tab
}

/** Shows the manual or tutorial page [id] in the help section; a page that does not open is ignored. */
internal fun PSD2LiveViewModel.showHelpPageImpl(id: String) {
    val page = Manual.page(id)?.takeIf { it.opens } ?: return
    helpPage = page.id
    helpTab = if (page.root == Manual.Root.MANUAL) HelpTab.MANUAL else HelpTab.TUTORIALS
    showStartPage(StartSection.HELP)
}

internal fun PSD2LiveViewModel.setSettingsTopicImpl(topic: SettingsTopic) {
    settingsTopic = topic
}

/** Shows [section], or returns to the workspace when it is already active and a model is open. */
internal fun PSD2LiveViewModel.toggleStartSectionImpl(section: StartSection) {
    if (activePage == AppPage.START && startSection == section) {
        if (hasOpenModel) showWorkspace()
        else if (section != StartSection.RECENT) setStartSection(StartSection.RECENT)
    } else {
        showStartPage(section)
    }
}

/** Closes [page]'s tab, returning to the workspace if a model is open or to Projects otherwise. */
internal fun PSD2LiveViewModel.closePageImpl(page: AppPage) {
    if (page == AppPage.PSD_GUIDE) {
        if (!psdGuide.saving) {
            showPage(page, PSD_GUIDE_CONTENT)
            psdGuide.requestClose()
        }
        return
    }
    if (page == AppPage.START && activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
    openPages = openPages - page
    if (activePage == page) {
        if (hasOpenModel) activePage = null else showStartPage(StartSection.RECENT)
    }
}

/** Back to the active workspace, every page keeping its tab. */
internal fun PSD2LiveViewModel.showWorkspaceImpl() {
    if (activePage == AppPage.START && startSection == StartSection.SETTINGS) endSettingsPage()
    activePage = null
}

internal fun PSD2LiveViewModel.clearPageModuleRequestImpl() {
    requestedPageModule = null
}

internal fun PSD2LiveViewModel.setPageArrangementImpl(page: AppPage, arrangement: PageArrangement) {
    if (pageArrangement(page) == arrangement) return
    pageArrangements[page] = arrangement
    AppSettings.setPageArrangement(page, arrangement)
}

/** Shows or hides one panel of [page]'s dock. */
internal fun PSD2LiveViewModel.setPageModuleVisibleImpl(page: AppPage, module: String, visible: Boolean) {
    val current = pageArrangement(page)
    setPageArrangement(page, current.copy(hiddenModules = if (visible) current.hiddenModules - module else current.hiddenModules + module))
}

/** [page]'s panels back where they start, every one shown. */
internal fun PSD2LiveViewModel.resetPageArrangementImpl(page: AppPage) {
    setPageArrangement(page, PageArrangement())
}

internal fun PSD2LiveViewModel.setStartSection(section: StartSection) {
    if (startSection == StartSection.SETTINGS && section != StartSection.SETTINGS) endSettingsPage()
    startSection = section
}

internal fun PSD2LiveViewModel.setStartChoicesImpl(choices: StartPresetChoices) {
    startChoices = choices
    AppSettings.startChoices = choices
}

/** Whether the start page's presets can apply to the model open now: one generated from a PSD. */
internal fun PSD2LiveViewModel.startPresetsApplyToCurrent(state: PSD2LiveState = _state.value) : Boolean =
    startChoices.modifiers == null && state.rigEdits.modifierStack == null &&
        state.previewModel != null && !state.meshOnly &&
        state.atlas.mode != io.github.psd2live.document.atlas.AtlasMode.EXTERNAL

internal fun PSD2LiveViewModel.setLanguageImpl(language: AppLanguage) {
	val ready = tr("status.ready")
	I18n.setLanguage(language)
	// The window is rebuilt for the new language (see main); the idle status line is state, so it is re-read here.
	updateState { it.copy(currentLanguage = language, statusText = if (it.statusText == ready) tr("status.ready") else it.statusText) }
	schedulePreviewRebuild()
}

internal fun PSD2LiveViewModel.setUiScaleImpl(scale: Float) {
	val clamped = (kotlin.math.round(scale.coerceIn(0.75f, 3.0f) * 100) / 100f)
	AppSettings.uiScale = clamped
	updateState { it.copy(uiScale = clamped) }
}

internal fun PSD2LiveViewModel.setFontScaleImpl(scale: Float) {
	val clamped = (kotlin.math.round(scale.coerceIn(0.85f, 1.5f) * 100) / 100f)
	AppSettings.fontScale = clamped
	updateState { it.copy(fontScale = clamped) }
}

internal fun PSD2LiveViewModel.setThemeImpl(id: String) {
	val colors = ThemeCatalog.resolve(id, _state.value.customThemes)
	AppSettings.themeId = id
	AppSettings.rememberLastThemeId(colors.isDark, id)
	updateState { it.copy(themeId = id, toolColors = colors) }
}

internal fun PSD2LiveViewModel.setCanvasBackgroundImpl(background: CanvasBackground) {
	AppSettings.canvasBackground = background
	updateState { it.copy(canvasBackground = background) }
}

/** Flips between the dark and the light theme used last, so a custom theme survives the round trip. */
internal fun PSD2LiveViewModel.toggleDarkThemeImpl() {
	val state = _state.value
	val target = AppSettings.lastThemeId(!state.darkTheme)
	val exists = ThemeCatalog.isBuiltIn(target) || state.customThemes.any { it.id == target }
	val resolved = if (exists && ThemeCatalog.resolve(target, state.customThemes).isDark != state.darkTheme) target
		else if (state.darkTheme) ThemeCatalog.LIGHT_ID else ThemeCatalog.DARK_ID
	setTheme(resolved)
}

/** Copies theme [fromId] into a new custom theme and selects it. */
internal fun PSD2LiveViewModel.duplicateThemeImpl(fromId: String) {
	val state = _state.value
	val source = state.customThemes.firstOrNull { it.id == fromId }
	val baseName = source?.name ?: tr(ThemeCatalog.builtIn(fromId).nameKey)
	val theme = CustomTheme(
		id = ThemeCatalog.newCustomId(),
		name = tr("theme.custom.copyName", baseName),
		baseId = source?.baseId ?: ThemeCatalog.builtIn(fromId).id,
		overrides = source?.overrides ?: emptyMap(),
	)
	saveCustomThemes(state.customThemes + theme)
	setTheme(theme.id)
}

/** Applied at once but written out after a pause, since a colour drag sends an edit per frame. */
internal fun PSD2LiveViewModel.updateCustomThemeImpl(theme: CustomTheme) {
	val themes = _state.value.customThemes.map { if (it.id == theme.id) theme else it }
	saveCustomThemes(themes, debounce = true)
	if (_state.value.themeId == theme.id) {
		val colors = theme.resolve()
		updateState { it.copy(toolColors = colors) }
	}
}

internal fun PSD2LiveViewModel.deleteCustomThemeImpl(id: String) {
	val removed = _state.value.customThemes.firstOrNull { it.id == id } ?: return
	saveCustomThemes(_state.value.customThemes - removed)
	if (_state.value.themeId == id) setTheme(removed.baseId)
}

/** Adds a theme pasted as [ThemeCodec] text and selects it; false when [text] is not a theme. */
internal fun PSD2LiveViewModel.importThemeImpl(text: String) : Boolean {
	val decoded = ThemeCodec.decode(text, ThemeCatalog.newCustomId()) ?: return false
	val theme = if (decoded.name.isBlank()) decoded.copy(name = tr("theme.custom.imported")) else decoded
	saveCustomThemes(_state.value.customThemes + theme)
	setTheme(theme.id)
	return true
}

internal fun PSD2LiveViewModel.saveCustomThemes(themes: List<CustomTheme>, debounce: Boolean = false) {
	updateState { it.copy(customThemes = themes) }
	customThemeSaveJob?.cancel()
	if (debounce) {
		customThemeSaveJob = scope.launch {
			delay(400)
			AppSettings.saveCustomThemes(themes)
		}
	} else {
		AppSettings.saveCustomThemes(themes)
	}
}

internal fun PSD2LiveViewModel.zoomInImpl() {
	val current = _state.value.uiScale
	val next = zoomScaleSteps.firstOrNull { it > current + 0.03f } ?: (current + 0.25f).coerceAtMost(3.0f)
	setUiScale(next)
}

internal fun PSD2LiveViewModel.zoomOutImpl() {
	val current = _state.value.uiScale
	val next = zoomScaleSteps.asReversed().firstOrNull { it < current - 0.03f } ?: (current - 0.25f).coerceAtLeast(0.75f)
	setUiScale(next)
}

internal fun PSD2LiveViewModel.resetZoomImpl() {
	val def = AppSettings.defaultUiScale()
	setUiScale(def)
	setFontScale(1.0f)
}

/**
 * Restores the interaction preferences that [AppSettings.resetToDefaults] clears on disk.
 *
 * Deliberately not routed through setters that mark the project dirty: a global UI preference
 * is not part of the project, and "Reset Defaults" must not leave an opened project looking unsaved.
 */
internal fun PSD2LiveViewModel.resetInteractionPrefsImpl() {
	restorePrompts()
}

/** Turns [prompt] on or off ("Don't show again"); a global preference, so the project stays clean. */
internal fun PSD2LiveViewModel.setPromptEnabledImpl(prompt: AppPrompt, enabled: Boolean) {
	AppSettings.setPromptEnabled(prompt, enabled)
	val updated = if (enabled) _state.value.mutedPrompts - prompt else _state.value.mutedPrompts + prompt
	updateState { it.copy(mutedPrompts = updated) }
	if (psdGuideDelegate.isInitialized()) psdGuide.syncPrompts(updated)
}

/** Turns every prompt muted with "Don't show again" back on. */
internal fun PSD2LiveViewModel.restorePromptsImpl() {
	AppPrompt.entries.forEach { AppSettings.setPromptEnabled(it, true) }
	updateState { it.copy(mutedPrompts = emptySet()) }
	if (psdGuideDelegate.isInitialized()) psdGuide.syncPrompts(emptySet())
}

/** Opens the settings section on [topic]. */
internal fun PSD2LiveViewModel.openSettingsImpl(topic: SettingsTopic) {
	settingsTopic = topic
	showStartPage(StartSection.SETTINGS)
}

/** Leaving the settings page: a shortcut being recorded is dropped and the canvas takes the keys again. */
internal fun PSD2LiveViewModel.endSettingsPage() {
	updateState {
		it.copy(
			// A capture left dangling would swallow every key from here on.
			keyCapture = null,
			focusCanvasRequest = it.focusCanvasRequest + 1,
		)
	}
}

// ---- Texture workspace (Immediate-Mode, [AtlasWorkspaceController]) ----
