/** Top-level File, View, Model, and Help menus for the application title bar. */
package io.github.psd2live.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.RecentFileKind
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.WindowMode
import io.github.psd2live.ui.state.rememberExistingRecentFiles
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.tutorial.LocalTutorialTargets
import io.github.psd2live.ui.tutorial.TutorialId
import io.github.psd2live.ui.tutorial.TutorialOverlay
import io.github.psd2live.ui.tutorial.TutorialStep
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget

@Composable
internal fun TitleBarMenus(
	activeMenu: String?,
	activeSubmenu: String?,
	activeExportGroup: String?,
	onActiveMenuChange: (String?) -> Unit,
	onActiveSubmenuChange: (String?) -> Unit,
	onActiveExportGroupChange: (String?) -> Unit,
	isBusy: Boolean,
	hasInput: Boolean,
	canScanMeshSplits: Boolean,
	folders: List<MenuFolder>,
	windowMode: WindowMode,
	keymap: Keymap,
	recentFiles: List<String>,
	onOpenPsd: () -> Unit,
	onReplaceCmo3: () -> Unit,
	onNewCmo3: () -> Unit,
	onNewLayout: () -> Unit,
	onNewWindow: () -> Unit,
	onAddReferenceImage: () -> Unit,
	onOpenProject: () -> Unit,
	onOpenRecent: (String) -> Unit,
	onClearRecent: () -> Unit,
	onSaveProject: () -> Unit,
	onSaveProjectAs: () -> Unit,
	onReanalyze: () -> Unit,
	onReloadPsd: () -> Unit,
	onReexportPsd: () -> Unit,
	onOpenFolder: (String) -> Unit,
	onExportMoc3: () -> Unit,
	onExportCmo3: () -> Unit,
	onExportAs: (String) -> Unit,
	onClose: () -> Unit,
	onZoomIn: () -> Unit,
	onZoomOut: () -> Unit,
	onResetZoom: () -> Unit,
	onStartScreen: () -> Unit,
	onMeshSplitScan: () -> Unit,
	onTextureEnhance: () -> Unit,
	hdProjectRasterCount: Int,
	hdProjectRecommendCount: Int,
	hdProjectActiveCount: Int,
	onMeasureProjectHd: () -> Unit,
	onApplyProjectHd: () -> Unit,
	onRestoreProjectHd: () -> Unit,
	onFindReplace: () -> Unit,
	onConvertIds: () -> Unit,
	canUpdateGeneration: Boolean,
	onUpdateGeneration: () -> Unit,
	onPreviewGenerationUpdate: () -> Unit,
	onShowHistory: () -> Unit,
	onNewEditTab: () -> Unit,
	onNewPreviewTab: () -> Unit,
	onDuplicateTab: () -> Unit,
	onCloseTab: () -> Unit,
	onNextTab: () -> Unit,
	onPrevTab: () -> Unit,
	onOpenHelp: () -> Unit,
	onOpenUpdates: () -> Unit,
	onCheckUpdates: () -> Unit,
	tutorialMenuForce: String?,
	tutorialHighlightTarget: TutorialTargetId?,
	tutorialId: TutorialId?,
	tutorialStep: TutorialStep?,
	tutorialStepIndex: Int,
	tutorialReviewing: Boolean,
	tutorialIsFirstStep: Boolean,
	onTutorialNext: () -> Unit,
	onTutorialPrevious: () -> Unit,
	onTutorialSkip: () -> Unit,
	onTutorialExit: () -> Unit,
	onOpenUrl: (String) -> Unit,
) {
	val closeAll = {
		onActiveMenuChange(null)
		onActiveSubmenuChange(null)
		onActiveExportGroupChange(null)
	}
	val clearSubmenu = { onActiveSubmenuChange(null) }
	val runAction: (() -> Unit) -> () -> Unit = { action ->
		{
			closeAll()
			action()
		}
	}

	@Composable
	fun MenuEntry(
		id: String,
		titleKey: String,
		minWidth: Dp,
		maxWidth: Dp,
		modifier: Modifier = Modifier,
		menuModifier: Modifier = Modifier,
		allowTutorialForce: Boolean = false,
		tutorialOverlay: (@Composable () -> Unit)? = null,
		content: @Composable ColumnScope.() -> Unit,
	) {
		val forced = allowTutorialForce && tutorialMenuForce == id
		TitleBarMenuItem(
			title = tr(titleKey),
			isOpen = activeMenu == id,
			onToggle = {
				onActiveSubmenuChange(null)
				onActiveMenuChange(if (activeMenu == id) null else id)
			},
			onHoverWhenActive = {
				if (activeMenu != null && activeMenu != id) {
					onActiveMenuChange(id)
					onActiveSubmenuChange(null)
				}
			},
			modifier = modifier,
		) {
			AppSeamlessDropdownMenu(
				expanded = activeMenu == id || forced,
				onDismissRequest = { if (!forced) closeAll() },
				modifier = Modifier.widthIn(min = minWidth, max = maxWidth).then(menuModifier),
				tutorialOverlay = tutorialOverlay,
				content = content,
			)
		}
	}

	val showFileMenuCoach = tutorialId != null && tutorialStep != null &&
		(tutorialHighlightTarget == TutorialTargetId.FILE_IMPORT ||
			tutorialHighlightTarget == TutorialTargetId.FILE_EXPORT ||
			tutorialHighlightTarget == TutorialTargetId.FILE_MENU_BODY)

	// 1. File Menu
	MenuEntry(
		id = "file",
		titleKey = "menu.file",
		minWidth = 220.dp,
		maxWidth = 280.dp,
		modifier = Modifier.tutorialTarget(TutorialTargetId.FILE_MENU),
		menuModifier = Modifier.tutorialTarget(TutorialTargetId.FILE_MENU_BODY),
		allowTutorialForce = true,
		tutorialOverlay = if (showFileMenuCoach) {
			{
				LocalTutorialTargets.current?.let { registry ->
					TutorialOverlay(
						tutorialId = tutorialId,
						step = tutorialStep,
						stepIndex = tutorialStepIndex,
						registry = registry,
						keymap = keymap,
						reviewing = tutorialReviewing,
						isFirstStep = tutorialIsFirstStep,
						onNext = onTutorialNext,
						onPrevious = onTutorialPrevious,
						onSkip = onTutorialSkip,
						onExit = onTutorialExit,
						onFinish = onTutorialExit,
					)
				}
			}
		} else null,
	) {
		AppMenuItem(text = tr("menu.file.startPage"), onHover = clearSubmenu, onClick = runAction(onStartScreen))
		AppMenuItem(text = tr("menu.file.newWindow"), onHover = clearSubmenu, onClick = runAction(onNewWindow))
		AppMenuSeparator()

		// Project
		AppMenuItem(text = tr("project.open"), shortcut = keymap.labelFor(ShortcutAction.OPEN_PROJECT), enabled = !isBusy, onHover = clearSubmenu, onClick = runAction(onOpenProject))
		val recent = rememberExistingRecentFiles(recentFiles)
		AppSubmenuItem(
			text = tr("menu.file.recent"),
			isOpen = activeSubmenu == "recent",
			onOpen = { onActiveSubmenuChange("recent") },
			onDismiss = { if (activeSubmenu == "recent") onActiveSubmenuChange(null) },
		) {
			if (recent.isNullOrEmpty()) {
				AppMenuItem(text = tr(if (recent == null) "menu.file.recent.checking" else "menu.file.recent.empty"), enabled = false, onClick = {})
			} else {
				recent.forEach { file ->
					AppMenuItem(
						text = file.name,
						// The folder tells apart files of one name; the start screen shows the whole path.
						shortcut = file.directory.substringAfterLast('\\').substringAfterLast('/'),
						enabled = !isBusy,
						icon = { tint ->
							when (file.kind) {
								RecentFileKind.PROJECT -> IconFolder(Modifier.size(14.dp), tint)
								RecentFileKind.PSD -> IconPsd(Modifier.size(14.dp), tint)
							}
						},
						onClick = { closeAll(); onOpenRecent(file.path) },
					)
				}
			}
			AppMenuSeparator()
			AppMenuItem(
				text = tr("menu.file.recent.clear"),
				enabled = recentFiles.isNotEmpty(),
				onClick = runAction(onClearRecent),
			)
		}
		AppMenuItem(text = tr("project.save"), shortcut = keymap.labelFor(ShortcutAction.SAVE_PROJECT), enabled = hasInput, onHover = clearSubmenu, onClick = runAction(onSaveProject))
		AppMenuItem(text = tr("project.saveAs"), shortcut = keymap.labelFor(ShortcutAction.SAVE_PROJECT_AS), enabled = hasInput, onHover = clearSubmenu, onClick = runAction(onSaveProjectAs))

		AppMenuSeparator()

		// New: a project from a PSD, a cmo3 or an empty layout canvas.
		AppSubmenuItem(
			text = tr("menu.file.new"),
			isOpen = activeSubmenu == "import" ||
				(tutorialMenuForce == "file" && tutorialHighlightTarget == TutorialTargetId.FILE_IMPORT),
			onOpen = { onActiveSubmenuChange("import") },
			onDismiss = { if (activeSubmenu == "import") onActiveSubmenuChange(null) },
		) {
			AppMenuItem(
				text = tr("menu.file.openPsd"),
				shortcut = keymap.labelFor(ShortcutAction.OPEN_PSD),
				highlighted = tutorialHighlightTarget == TutorialTargetId.FILE_IMPORT,
				modifier = Modifier.tutorialTarget(TutorialTargetId.FILE_IMPORT),
				onClick = runAction(onOpenPsd),
			)
			AppMenuItem(text = tr("cmo3.new"), enabled = !isBusy, onClick = runAction(onNewCmo3))
			AppMenuItem(text = tr("menu.file.newLayout"), enabled = !isBusy, onClick = runAction(onNewLayout))
		}

		AppMenuItem(
			text = tr("references.add"),
			enabled = hasInput && !isBusy,
			onHover = clearSubmenu,
			onClick = runAction(onAddReferenceImage),
		)

		AppMenuSeparator()

		// Export: unified cascading menu organized into 6 categories.
		val isTutorialExport = tutorialMenuForce == "file" && tutorialHighlightTarget == TutorialTargetId.FILE_EXPORT
		fun runExportLeaf(leaf: ExportMenuLeaf) {
			closeAll()
			when (val action = leaf.action) {
				ExportMenuAction.Moc3 -> onExportMoc3()
				ExportMenuAction.Cmo3 -> onExportCmo3()
				ExportMenuAction.SourcePsd -> onReexportPsd()
				is ExportMenuAction.Target -> onExportAs(action.targetId)
			}
		}
		AppSubmenuItem(
			text = tr("menu.file.export"),
			isOpen = activeSubmenu == "export" || isTutorialExport,
			onOpen = { onActiveSubmenuChange("export") },
			onDismiss = {
				if (activeSubmenu == "export") {
					onActiveSubmenuChange(null)
					onActiveExportGroupChange(null)
				}
			},
		) {
			exportMenuNodes.forEach { node ->
				when (node) {
					ExportMenuNode.Separator -> AppMenuSeparator()
					is ExportMenuNode.Item -> {
						val leaf = node.leaf
						val highlight = leaf.isTutorialExportTarget && tutorialHighlightTarget == TutorialTargetId.FILE_EXPORT
						AppMenuItem(
							text = tr(leaf.labelKey),
							shortcut = leaf.shortcutAction?.let(keymap::labelFor),
							enabled = hasInput && !isBusy,
							highlighted = highlight,
							modifier = if (leaf.isTutorialExportTarget) Modifier.tutorialTarget(TutorialTargetId.FILE_EXPORT) else Modifier,
							onHover = { onActiveExportGroupChange(null) },
							onClick = { runExportLeaf(leaf) },
						)
					}
					is ExportMenuNode.Group -> {
						val hasTutorialLeaf = node.items.any { it.isTutorialExportTarget }
						AppSubmenuItem(
							text = tr(node.labelKey),
							isOpen = activeExportGroup == node.id || (isTutorialExport && hasTutorialLeaf),
							onOpen = { onActiveExportGroupChange(node.id) },
							onDismiss = { if (activeExportGroup == node.id) onActiveExportGroupChange(null) },
						) {
							node.items.forEach { leaf ->
								val highlight = leaf.isTutorialExportTarget && tutorialHighlightTarget == TutorialTargetId.FILE_EXPORT
								AppMenuItem(
									text = tr(leaf.labelKey),
									shortcut = leaf.shortcutAction?.let(keymap::labelFor),
									enabled = hasInput && !isBusy,
									highlighted = highlight,
									modifier = if (leaf.isTutorialExportTarget) Modifier.tutorialTarget(TutorialTargetId.FILE_EXPORT) else Modifier,
									onClick = { runExportLeaf(leaf) },
								)
							}
						}
					}
				}
			}
		}
		AppSubmenuItem(
			text = tr("menu.file.openFolder"),
			isOpen = activeSubmenu == "folders",
			onOpen = { onActiveSubmenuChange("folders") },
			onDismiss = { if (activeSubmenu == "folders") onActiveSubmenuChange(null) },
		) {
			folders.forEach { folder ->
				if (folder.startsGroup) AppMenuSeparator()
				AppMenuItem(
					text = folder.label,
					enabled = folder.path != null,
					icon = { tint -> IconFolder(Modifier.size(14.dp), tint) },
					onClick = { closeAll(); folder.path?.let(onOpenFolder) },
				)
			}
		}

		AppMenuSeparator()

		AppMenuItem(
			text = tr("menu.file.exit"),
			shortcut = "Alt+F4",
			onHover = clearSubmenu,
			onClick = runAction(onClose),
		)
	}

	// 2. View Menu. The per-tab canvas options live in the tab strip's dropdown menu.
	MenuEntry(
		id = "view",
		titleKey = "menu.view",
		minWidth = 210.dp,
		maxWidth = 280.dp,
	) {
		AppMenuHeader(tr("menu.view.tabs"))
		AppMenuItem(text = tr("tab.new.edit"), shortcut = keymap.labelFor(ShortcutAction.NEW_EDIT_TAB), onHover = clearSubmenu, onClick = runAction(onNewEditTab))
		AppMenuItem(text = tr("tab.new.preview"), shortcut = keymap.labelFor(ShortcutAction.NEW_PREVIEW_TAB), onHover = clearSubmenu, onClick = runAction(onNewPreviewTab))
		AppMenuItem(text = tr("tab.new.history"), shortcut = keymap.labelFor(ShortcutAction.OPEN_HISTORY_TAB), onHover = clearSubmenu, onClick = runAction(onShowHistory))
		AppMenuSeparator()
		AppMenuItem(text = tr("tab.duplicate"), shortcut = keymap.labelFor(ShortcutAction.DUPLICATE_TAB), onHover = clearSubmenu, onClick = runAction(onDuplicateTab))
		AppMenuItem(text = tr("tab.close"), shortcut = keymap.labelFor(ShortcutAction.CLOSE_TAB), onHover = clearSubmenu, onClick = runAction(onCloseTab))
		AppMenuItem(text = tr("tab.next"), shortcut = keymap.labelFor(ShortcutAction.NEXT_TAB), onHover = clearSubmenu, onClick = runAction(onNextTab))
		AppMenuItem(text = tr("tab.prev"), shortcut = keymap.labelFor(ShortcutAction.PREV_TAB), onHover = clearSubmenu, onClick = runAction(onPrevTab))

		AppMenuSeparator()

		AppMenuHeader(tr("menu.view.category.zoom"))
		AppMenuItem(text = tr("menu.view.zoomIn"), shortcut = keymap.labelFor(ShortcutAction.ZOOM_IN), onHover = clearSubmenu, onClick = runAction(onZoomIn))
		AppMenuItem(text = tr("menu.view.zoomOut"), shortcut = keymap.labelFor(ShortcutAction.ZOOM_OUT), onHover = clearSubmenu, onClick = runAction(onZoomOut))
		AppMenuItem(text = tr("menu.view.zoomReset"), shortcut = keymap.labelFor(ShortcutAction.ZOOM_RESET), onHover = clearSubmenu, onClick = runAction(onResetZoom))
		AppMenuItem(
			text = tr(if (windowMode == WindowMode.FULLSCREEN) "menu.view.exitFullscreen" else "menu.view.fullscreen"),
			shortcut = keymap.labelFor(ShortcutAction.TOGGLE_FULLSCREEN),
			onHover = clearSubmenu,
			onClick = { closeAll(); AppSettings.toggleFullscreen() },
		)
	}

	// 3. Model menu: operations on the open model as a whole. Its id stays "tools" for the tutorials.
	MenuEntry(
		id = "tools",
		titleKey = "menu.tools",
		minWidth = 180.dp,
		maxWidth = 240.dp,
		modifier = Modifier.tutorialTarget(TutorialTargetId.TOOLS_MENU),
		allowTutorialForce = true,
	) {
		AppMenuItem(text = tr("menu.file.reanalyze"), shortcut = keymap.labelFor(ShortcutAction.REANALYZE), enabled = hasInput && !isBusy, onHover = clearSubmenu, onClick = runAction(onReanalyze))
		AppMenuItem(text = tr("menu.file.reloadPsd"), shortcut = keymap.labelFor(ShortcutAction.RELOAD_PSD), enabled = hasInput && !isBusy, onHover = clearSubmenu, onClick = runAction(onReloadPsd))
		AppMenuItem(text = tr("cmo3.replace"), enabled = !isBusy, onHover = clearSubmenu, onClick = runAction(onReplaceCmo3))

		AppMenuSeparator()

		AppMenuItem(text = tr("menu.tools.meshSplit"), enabled = canScanMeshSplits && !isBusy, onHover = clearSubmenu, onClick = runAction(onMeshSplitScan))
		AppMenuItem(text = tr("menu.tools.textureEnhance"), shortcut = keymap.labelFor(ShortcutAction.TEXTURE_ENHANCE), enabled = hasInput && !isBusy, onHover = clearSubmenu, onClick = runAction(onTextureEnhance))
		if (hasInput && (hdProjectRasterCount > 1 || hdProjectRecommendCount > 0 || hdProjectActiveCount > 0)) {
			AppSubmenuItem(
				text = tr("menu.tools.adaptiveHd"),
				isOpen = activeSubmenu == "adaptiveHd",
				onOpen = { onActiveSubmenuChange("adaptiveHd") },
				onDismiss = { if (activeSubmenu == "adaptiveHd") onActiveSubmenuChange(null) },
			) {
				if (hdProjectRasterCount > 1) {
					AppMenuItem(text = tr("layers.hd.measureProject", hdProjectRasterCount), enabled = !isBusy, onClick = runAction(onMeasureProjectHd))
				}
				if (hdProjectRecommendCount > 0) {
					AppMenuItem(text = tr("layers.hd.applyProject", hdProjectRecommendCount), enabled = !isBusy, onClick = runAction(onApplyProjectHd))
				}
				if (hdProjectActiveCount > 0) {
					AppMenuItem(text = tr("layers.hd.restoreProject", hdProjectActiveCount), enabled = !isBusy, onClick = runAction(onRestoreProjectHd))
				}
			}
		}

		AppMenuSeparator()

		AppMenuItem(text = tr("objectOps.findReplace"), enabled = hasInput && !isBusy, onHover = clearSubmenu, onClick = runAction(onFindReplace))
		AppMenuItem(text = tr("objectOps.convertIds"), enabled = hasInput && !isBusy, onHover = clearSubmenu, onClick = runAction(onConvertIds))

		AppMenuSeparator()

		AppMenuItem(text = tr("menu.tools.updateGeneration"), enabled = hasInput && !isBusy && canUpdateGeneration, onHover = clearSubmenu, onClick = runAction(onUpdateGeneration))
		AppMenuItem(text = tr("menu.tools.previewGenerationUpdate"), enabled = hasInput && !isBusy && canUpdateGeneration, onHover = clearSubmenu, onClick = runAction(onPreviewGenerationUpdate))
	}

	// 4. Help Menu
	MenuEntry(
		id = "help",
		titleKey = "menu.help",
		minWidth = 160.dp,
		maxWidth = 240.dp,
	) {
		AppMenuItem(text = tr("menu.help.open"), shortcut = keymap.labelFor(ShortcutAction.OPEN_HELP), onHover = clearSubmenu, onClick = runAction(onOpenHelp))
		AppMenuItem(text = tr("start.nav.updates"), onHover = clearSubmenu, onClick = runAction(onOpenUpdates))
		AppMenuItem(text = tr("menu.help.checkUpdates"), onHover = clearSubmenu, onClick = runAction(onCheckUpdates))
		AppMenuSeparator()
		AppSubmenuItem(
			text = tr("menu.help.online"),
			isOpen = activeSubmenu == "online",
			onOpen = { onActiveSubmenuChange("online") },
			onDismiss = { if (activeSubmenu == "online") onActiveSubmenuChange(null) },
		) {
			for ((key, url) in HelpLinks) {
				AppMenuItem(text = tr(key), onClick = { closeAll(); onOpenUrl(url) })
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TitleBarMenuItem(
	title: String,
	isOpen: Boolean,
	onToggle: () -> Unit,
	onHoverWhenActive: () -> Unit,
	modifier: Modifier = Modifier,
	content: @Composable () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var isHovered by remember { mutableStateOf(false) }
	val fill by animateColorAsState(
		when {
			isOpen -> colors.controlHover
			isHovered -> colors.controlHover.copy(alpha = 0.6f)
			else -> Color.Transparent
		},
		tween(Motion.Instant, easing = LinearOutSlowInEasing),
	)

	// The whole height of the bar answers the pointer; the fill sits inside it, as a control's does.
	Box(
		modifier = modifier
			.fillMaxHeight()
			.pressScale()
			.handCursor()
			.onPointerEvent(PointerEventType.Enter) {
				isHovered = true
				onHoverWhenActive()
			}
			.onPointerEvent(PointerEventType.Exit) {
				isHovered = false
			}
			.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onToggle)
			.padding(vertical = 4.dp),
		contentAlignment = Alignment.Center,
	) {
		Box(
			Modifier.fillMaxHeight().background(fill, RoundedCornerShape(Corners.Control)).padding(horizontal = MenuTitleInset),
			contentAlignment = Alignment.Center,
		) {
			Text(
				text = title,
				style = typography.body.copy(fontSize = 11.5.sp),
				color = colors.textPrimary,
			)
		}
		content()
	}
}
