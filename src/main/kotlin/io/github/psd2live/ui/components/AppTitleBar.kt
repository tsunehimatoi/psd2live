/** Custom application title bar hosting top-level menus, draggable title area, and window controls. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.WindowState
import io.github.psd2live.i18n.AppLanguage
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.SidebarSide
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.TutorialStep
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.utils.LocalNativeTitleBar
import io.github.psd2live.ui.utils.MacShell
import io.github.psd2live.ui.utils.MainWindowModes
import io.github.psd2live.ui.utils.NativeTitleBar
import java.awt.EventQueue
import java.awt.MouseInfo
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent

/** A folder the File menu opens; [path] is null, or not a folder, when there is none to open. */
@Immutable
data class MenuFolder(val label: String, val path: String?, val startsGroup: Boolean = false)

/** The web pages the Help menu opens, in its order: label key to address. */
internal val HelpLinks = listOf(
	"menu.help.github" to DesktopUtils.GITHUB_REPO_URL,
	"menu.help.docs" to DesktopUtils.GITHUB_DOCS_URL,
	"menu.help.examples" to DesktopUtils.EXAMPLES_REPO_URL,
	"menu.help.releases" to DesktopUtils.GITHUB_RELEASES_URL,
	"menu.help.issues" to DesktopUtils.GITHUB_ISSUES_URL,
)

/** One title-bar layout toggle: the panels docked on [side] of the canvases. */
data class SidebarToggle(
	val side: SidebarSide,
	/** Whether any panel on that side is shown. */
	val active: Boolean,
	/** Titles of the panels on that side, listed in the tooltip. */
	val modules: List<String>,
	/** The tutorial's hierarchy step points at whichever toggle hides the hierarchy. */
	val hostsHierarchy: Boolean = false,
)

@Composable
fun AppTitleBar(
	modifier: Modifier = Modifier,
	window: ComposeWindow? = null,
	windowState: WindowState,
	isBusy: Boolean,
	hasInput: Boolean,
	canScanMeshSplits: Boolean = hasInput,
	folders: List<MenuFolder> = emptyList(),
	currentLanguage: AppLanguage,
	darkTheme: Boolean = true,
	keymap: Keymap = Keymap.DEFAULT,
	/** Only the sides the active workspace docks panels on; a side with none gets no button. */
	sidebarToggles: List<SidebarToggle> = emptyList(),
	onToggleSidebar: (SidebarSide) -> Unit = {},
	onOpenPsd: () -> Unit,
	onReplaceCmo3: () -> Unit = {},
	onNewCmo3: () -> Unit = {},
	onNewLayout: () -> Unit = {},
	onNewWindow: () -> Unit = {},
	onAddReferenceImage: () -> Unit = {},
	onOpenProject: () -> Unit,
	/** Recently opened projects and PSDs, newest first; File > Open Recent lists those that still exist. */
	recentFiles: List<String> = emptyList(),
	onOpenRecent: (String) -> Unit = {},
	onClearRecent: () -> Unit = {},
	onSaveProject: () -> Unit,
	onSaveProjectAs: () -> Unit,
	projectTitle: String,
	onReanalyze: () -> Unit,
	/** Model > Reload PSD: refreshes the linked PSD's images, keeping the rig. */
	onReloadPsd: () -> Unit = {},
	onReexportPsd: () -> Unit,
	onOpenFolder: (String) -> Unit = {},
	onExportMoc3: () -> Unit,
	onExportCmo3: () -> Unit = onExportMoc3,
	/** Opens the export dialog of one neutral target, by id (File > Export). */
	onExportAs: (String) -> Unit = {},
	onClose: () -> Unit,
	onSetLanguage: (AppLanguage) -> Unit,
	onZoomIn: () -> Unit = {},
	onZoomOut: () -> Unit = {},
	onResetZoom: () -> Unit = {},
	onToggleTheme: () -> Unit = {},
	/** Whether the settings page is the one shown: its title-bar button reads as pressed. */
	settingsShown: Boolean = false,
	onShowSettings: () -> Unit = {},
	onStartScreen: () -> Unit = {},
	onMeshSplitScan: () -> Unit = {},
	onTextureEnhance: () -> Unit = {},
	hdProjectRasterCount: Int = 0,
	hdProjectRecommendCount: Int = 0,
	hdProjectActiveCount: Int = 0,
	onMeasureProjectHd: () -> Unit = {},
	onApplyProjectHd: () -> Unit = {},
	onRestoreProjectHd: () -> Unit = {},
	onFindReplace: () -> Unit = {},
	onConvertIds: () -> Unit = {},
	/** Tools > Upgrade split records: enabled while the document holds version 1 split records. */
	canUpdateGeneration: Boolean = false,
	onUpdateGeneration: () -> Unit = {},
	onPreviewGenerationUpdate: () -> Unit = {},
	onShowHistory: () -> Unit,
	onNewEditTab: () -> Unit = {},
	onNewPreviewTab: () -> Unit = {},
	onDuplicateTab: () -> Unit = {},
	onCloseTab: () -> Unit = {},
	onNextTab: () -> Unit = {},
	onPrevTab: () -> Unit = {},
	/** Opens the help page on the topic last read there. */
	onOpenHelp: () -> Unit = {},
	/** Opens the release notes / what's new page. */
	onOpenUpdates: () -> Unit = {},
	/** Checks GitHub Releases for a newer version. */
	onCheckUpdates: () -> Unit = {},
	tutorialMenuForce: String? = null,
	tutorialHighlightTarget: TutorialTargetId? = null,
	tutorialId: TutorialId? = null,
	tutorialStep: TutorialStep? = null,
	tutorialStepIndex: Int = 0,
	tutorialReviewing: Boolean = false,
	tutorialIsFirstStep: Boolean = false,
	onTutorialNext: () -> Unit = {},
	onTutorialPrevious: () -> Unit = {},
	onTutorialSkip: () -> Unit = {},
	onTutorialExit: () -> Unit = {},
	onTutorialMenuChanged: (String?) -> Unit = {},
	onOpenUrl: (String) -> Unit = { DesktopUtils.openBrowser(it) },
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val windowMode by AppSettings.windowModeFlow.collectAsState()

	// Track which menu is open (null if none)
	var activeMenu by remember { mutableStateOf<String?>(null) }
	var activeSubmenu by remember { mutableStateOf<String?>(null) }
	var activeExportGroup by remember { mutableStateOf<String?>(null) }

	// A forced menu must release focus when the tutorial moves on or exits.
	// Otherwise its popup keeps intercepting clicks on the next step's controls.
	var previousTutorialStep by remember { mutableStateOf<TutorialStep?>(null) }
	LaunchedEffect(tutorialStep, tutorialMenuForce) {
		if (tutorialStep != null || previousTutorialStep != null) {
			activeMenu = tutorialMenuForce
			activeSubmenu = null
			activeExportGroup = null
		}
		previousTutorialStep = tutorialStep
	}
	LaunchedEffect(activeMenu) {
		onTutorialMenuChanged(activeMenu)
	}
	LaunchedEffect(activeSubmenu) {
		if (activeSubmenu != "export") activeExportGroup = null
	}

	// Dragging state using absolute screen cursor coordinates
	var initialMouseLocation by remember { mutableStateOf<Point?>(null) }
	var initialWindowLocation by remember { mutableStateOf<Point?>(null) }

	// With the native frame, the system draws the window buttons and owns the bar's empty middle (drag, double-click,
	// Snap); the bar tells it its height and leaves room for the buttons it reports.
	val nativeTitleBar = LocalNativeTitleBar.current
	val systemTitleBar = window?.isUndecorated == false && NativeTitleBar.useSystemTitleBar(transparent = false)
	val currentWindowMode by rememberUpdatedState(windowMode)
	val density = LocalDensity.current
	var nativeInsets by remember(nativeTitleBar) { mutableStateOf(0.dp to 0.dp) }
	// The runtime lays its buttons out after a height or size change, so their room is read once that has run.
	val readNativeInsets = {
		if (nativeTitleBar != null) EventQueue.invokeLater {
			val scale = window?.graphicsConfiguration?.defaultTransform?.scaleX?.toFloat() ?: 1f
			val toDp = { inset: Float -> with(density) { (inset * scale).toDp() } }
			nativeInsets = toDp(nativeTitleBar.leftInset) to toDp(nativeTitleBar.rightInset)
		}
	}
	if (nativeTitleBar != null) {
		LaunchedEffect(nativeTitleBar, darkTheme) { nativeTitleBar.setDarkControls(darkTheme) }
		DisposableEffect(nativeTitleBar, window) {
			val resized = object : ComponentAdapter() {
				override fun componentResized(e: ComponentEvent) = readNativeInsets()
			}
			window?.addComponentListener(resized)
			readNativeInsets()
			onDispose { window?.removeComponentListener(resized) }
		}
	}
	// Homebrew JDK cannot report the traffic-light inset. The buttons overlay this bar, so leave their width.
	val macChrome = MacShell.active && window?.isUndecorated == false && nativeTitleBar == null
	val trafficInset = if (macChrome && windowMode != WindowMode.FULLSCREEN) 78.dp else 0.dp
	// The title is centered on the window, not in the gap between the menus and the toolbar buttons.
	var macBarWidth by remember { mutableStateOf(0) }
	var macSlotStart by remember { mutableStateOf(0) }
	var macSlotWidth by remember { mutableStateOf(0) }

	Row(
		modifier = modifier
			.fillMaxWidth()
			.height(32.dp)
			// The bar is the window's backdrop, like the gaps between the panels below it.
			.background(colors.windowBackground)
			.then(if (!macChrome) Modifier else Modifier.drawBehind {
				val y = size.height - 0.5f
				drawLine(colors.divider, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
			})
			.onGloballyPositioned { if (macChrome) macBarWidth = it.size.width }
			.then(
				if (nativeTitleBar == null) Modifier else Modifier
					.onGloballyPositioned { bar ->
						// The runtime takes the height in the window's units: pixels over the display scale.
						val scale = window?.graphicsConfiguration?.defaultTransform?.scaleY?.toFloat() ?: 1f
						nativeTitleBar.height = bar.size.height / scale
						readNativeInsets()
					}
					.titleBarHitTest(nativeTitleBar, client = true),
			),
		verticalAlignment = Alignment.CenterVertically,
	) {
		// --- LEFT: Tool Menus ---
		Row(
			modifier = Modifier.fillMaxHeight(),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Spacer(modifier = Modifier.width(6.dp + nativeInsets.first + trafficInset))
			TitleBarMenus(
				activeMenu = activeMenu,
				activeSubmenu = activeSubmenu,
				activeExportGroup = activeExportGroup,
				onActiveMenuChange = { activeMenu = it },
				onActiveSubmenuChange = { activeSubmenu = it },
				onActiveExportGroupChange = { activeExportGroup = it },
				isBusy = isBusy,
				hasInput = hasInput,
				canScanMeshSplits = canScanMeshSplits,
				folders = folders,
				windowMode = windowMode,
				keymap = keymap,
				recentFiles = recentFiles,
				onOpenPsd = onOpenPsd,
				onReplaceCmo3 = onReplaceCmo3,
				onNewCmo3 = onNewCmo3,
				onNewLayout = onNewLayout,
				onNewWindow = onNewWindow,
				onAddReferenceImage = onAddReferenceImage,
				onOpenProject = onOpenProject,
				onOpenRecent = onOpenRecent,
				onClearRecent = onClearRecent,
				onSaveProject = onSaveProject,
				onSaveProjectAs = onSaveProjectAs,
				onReanalyze = onReanalyze,
				onReloadPsd = onReloadPsd,
				onReexportPsd = onReexportPsd,
				onOpenFolder = onOpenFolder,
				onExportMoc3 = onExportMoc3,
				onExportCmo3 = onExportCmo3,
				onExportAs = onExportAs,
				onClose = onClose,
				onZoomIn = onZoomIn,
				onZoomOut = onZoomOut,
				onResetZoom = onResetZoom,
				onStartScreen = onStartScreen,
				onMeshSplitScan = onMeshSplitScan,
				onTextureEnhance = onTextureEnhance,
				hdProjectRasterCount = hdProjectRasterCount,
				hdProjectRecommendCount = hdProjectRecommendCount,
				hdProjectActiveCount = hdProjectActiveCount,
				onMeasureProjectHd = onMeasureProjectHd,
				onApplyProjectHd = onApplyProjectHd,
				onRestoreProjectHd = onRestoreProjectHd,
				onFindReplace = onFindReplace,
				onConvertIds = onConvertIds,
				canUpdateGeneration = canUpdateGeneration,
				onUpdateGeneration = onUpdateGeneration,
				onPreviewGenerationUpdate = onPreviewGenerationUpdate,
				onShowHistory = onShowHistory,
				onNewEditTab = onNewEditTab,
				onNewPreviewTab = onNewPreviewTab,
				onDuplicateTab = onDuplicateTab,
				onCloseTab = onCloseTab,
				onNextTab = onNextTab,
				onPrevTab = onPrevTab,
				onOpenHelp = onOpenHelp,
				onOpenUpdates = onOpenUpdates,
				onCheckUpdates = onCheckUpdates,
				tutorialMenuForce = tutorialMenuForce,
				tutorialHighlightTarget = tutorialHighlightTarget,
				tutorialId = tutorialId,
				tutorialStep = tutorialStep,
				tutorialStepIndex = tutorialStepIndex,
				tutorialReviewing = tutorialReviewing,
				tutorialIsFirstStep = tutorialIsFirstStep,
				onTutorialNext = onTutorialNext,
				onTutorialPrevious = onTutorialPrevious,
				onTutorialSkip = onTutorialSkip,
				onTutorialExit = onTutorialExit,
				onOpenUrl = onOpenUrl,
			)
		}

		// --- CENTER: Draggable Window Area & App Title ---
		Box(
			modifier = Modifier
				.weight(1f)
				.fillMaxHeight()
				.onGloballyPositioned {
					if (macChrome) {
						macSlotStart = it.positionInParent().x.toInt()
						macSlotWidth = it.size.width
					}
				}
				.then(
					if (systemTitleBar) Modifier
					else if (nativeTitleBar != null) Modifier.titleBarHitTest(nativeTitleBar, client = false)
					else Modifier
						.pointerInput(window) {
							detectTapGestures(onDoubleTap = { AppSettings.toggleMaximized() })
						}
						.pointerInput(window) {
							detectDragGestures(
								onDragStart = {
									initialMouseLocation = MouseInfo.getPointerInfo()?.location
									initialWindowLocation = window?.location
								},
								onDrag = { change, _ ->
									change.consume()
									val mouse = MouseInfo.getPointerInfo()?.location
									val initMouse = initialMouseLocation
									var initWin = initialWindowLocation
									// A full-screen window stays put; a maximized one comes off the edge under the pointer.
									if (mouse != null && initMouse != null && initWin != null && window != null && currentWindowMode != WindowMode.FULLSCREEN) {
										if (currentWindowMode == WindowMode.MAXIMIZED) {
											if (mouse.distance(initMouse) < 4.0) return@detectDragGestures
											initWin = MainWindowModes.restoreForDrag(window, mouse)
											initialWindowLocation = initWin
											initialMouseLocation = mouse
											return@detectDragGestures
										}
										window.setLocation(
											initWin.x + (mouse.x - initMouse.x),
											initWin.y + (mouse.y - initMouse.y),
										)
									}
								},
								onDragEnd = {
									initialMouseLocation = null
									initialWindowLocation = null
								},
								onDragCancel = {
									initialMouseLocation = null
									initialWindowLocation = null
								},
							)
						},
				),
			contentAlignment = Alignment.Center,
		) {
			val macTitleShift = if (macChrome && macBarWidth > 0 && macSlotWidth > 0) {
				macBarWidth / 2 - (macSlotStart + macSlotWidth / 2)
			} else 0
			Text(
				text = if (macChrome) projectTitle.substringAfterLast('/').substringAfterLast('\\') else "PSD2Live — $projectTitle",
				style = if (macChrome) typography.body.copy(fontFamily = FontFamily.Default, fontSize = 13.sp, fontWeight = FontWeight.Medium)
				else typography.caption.copy(fontSize = 11.5.sp),
				color = if (macChrome) colors.textPrimary else colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier
					.widthIn(max = 360.dp)
					.offset { IntOffset(macTitleShift, 0) }
					.padding(horizontal = 8.dp),
			)
		}

		// --- RIGHT: Layout toggles + Window Control Buttons ---
		TitleBarRightActions(
			sidebarToggles = sidebarToggles,
			onToggleSidebar = onToggleSidebar,
			currentLanguage = currentLanguage,
			languageMenuExpanded = activeMenu == "language",
			onToggleLanguageMenu = {
				activeSubmenu = null
				activeMenu = if (activeMenu == "language") null else "language"
			},
			onDismissLanguageMenu = {
				activeMenu = null
				activeSubmenu = null
			},
			onSetLanguage = onSetLanguage,
			darkTheme = darkTheme,
			onToggleTheme = onToggleTheme,
			useNativeControls = systemTitleBar || nativeTitleBar != null || (MacShell.active && window?.isUndecorated == false),
			nativeRightInset = nativeInsets.second,
			windowMode = windowMode,
			windowState = windowState,
			onClose = onClose,
		)
	}
}

/**
 * Tells the native title bar, on every pointer event over this element, whether the pointer is on the app's own
 * controls ([client]) or on the bar itself, which the system then drags, maximizes and snaps. The innermost element
 * decides: the bar marks itself client and its empty middle marks itself not.
 */
private fun Modifier.titleBarHitTest(titleBar: NativeTitleBar, client: Boolean): Modifier =
	pointerInput(titleBar, client) {
		awaitPointerEventScope {
			while (true) {
				val event = awaitPointerEvent(PointerEventPass.Initial)
				if (event.type != PointerEventType.Exit && event.type != PointerEventType.Scroll) titleBar.forceHitTest(client)
			}
		}
	}
