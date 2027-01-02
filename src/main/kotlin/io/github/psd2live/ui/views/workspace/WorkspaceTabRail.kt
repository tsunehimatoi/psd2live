/** Collapsible left navigation rail for workspaces, workflow pages, window modules, and settings. */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.ICON_FINE
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.state.AppPage
import io.github.psd2live.ui.state.EditorWorkspace
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.StartSection
import io.github.psd2live.ui.state.TextureEnhanceStage
import io.github.psd2live.ui.state.WorkspacePreset
import io.github.psd2live.ui.state.displayName
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.selectOrOpen
import io.github.psd2live.ui.views.texture.BarTooltip
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Width of the collapsible left workspace rail when expanded and collapsed. */
internal val WorkspaceRailExpandedWidth = 144.dp
internal val WorkspaceRailCollapsedWidth = 34.dp

/**
 * Collapsible vertical workspace tab rail on the left edge, matching the start hub's navigation rail.
 * Keeps every capability of [WorkspaceStrip]: page tabs, drag-to-reorder workspaces, inline rename,
 * context menu, middle-click close, preset creator, and the window modules menu.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WorkspaceTabRail(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	layoutModules: Set<String>,
	expanded: Boolean,
	onToggleExpanded: () -> Unit,
	onExpand: () -> Unit,
	onResetLayout: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val compact = !expanded
	val activePage = viewModel.activePage
	val enhanceUi by viewModel.textureEnhance.uiState.collectAsState()
	val enhanceProgress: Float? = when {
		enhanceUi.runtimeInstalling -> enhanceUi.runtimeInstallProgress.coerceIn(0f, 1f)
		enhanceUi.stage == TextureEnhanceStage.RUNNING -> (enhanceUi.progress?.overallProgress ?: 0f).coerceIn(0f, 1f)
		else -> null
	}
	val itemSpacing = 2.dp
	val itemSpacingPx = with(LocalDensity.current) { itemSpacing.toPx() }
	// Laid-out top edge and height of each workspace item, for vertical drag reordering.
	val itemBounds = remember { mutableStateMapOf<String, Pair<Float, Float>>() }
	val itemSlides = remember { mutableMapOf<String, Animatable<Float, AnimationVector1D>>() }
	val slideScope = rememberCoroutineScope()
	var draggingId by remember { mutableStateOf<String?>(null) }
	var settlingId by remember { mutableStateOf<String?>(null) }
	var dragPointerTop by remember { mutableFloatStateOf(0f) }
	var dragTop by remember { mutableFloatStateOf(0f) }

	fun slide(id: String) = itemSlides.getOrPut(id) { Animatable(0f) }

	fun slideFrom(id: String, shift: Float) {
		val offset = slide(id)
		slideScope.launch {
			offset.snapTo(offset.value - shift)
			offset.animateTo(0f, tween(Motion.Fold, easing = FastOutSlowInEasing))
		}
	}

	fun dragItem(id: String, amount: Float) {
		val workspaces = viewModel.state.value.workspaces
		val spans = workspaces.mapNotNull { itemBounds[it.id] }
		val height = itemBounds[id]?.second ?: return
		dragPointerTop += amount
		val minTop = spans.minOf { it.first }
		val maxTop = (spans.maxOf { it.first + it.second } - height).coerceAtLeast(minTop)
		dragTop = dragPointerTop.coerceIn(minTop, maxTop)
		var index = workspaces.indexOfFirst { it.id == id }
		val order = workspaces.toMutableList()
		while (true) {
			val (top, _) = itemBounds[id] ?: return
			val forward = order.getOrNull(index + 1)?.takeIf { next ->
				itemBounds[next.id]?.let { (t, h) -> dragTop + height > t + h / 2 } == true
			}
			val neighbour = forward ?: order.getOrNull(index - 1)?.takeIf { previous ->
				itemBounds[previous.id]?.let { (t, h) -> dragTop < t + h / 2 } == true
			} ?: return
			val (otherTop, otherHeight) = itemBounds.getValue(neighbour.id)
			val to = if (forward != null) index + 1 else index - 1
			viewModel.moveWorkspace(id, to)
			order.add(to, order.removeAt(index))
			index = to
			val ownTop = if (forward != null) top + otherHeight + itemSpacingPx else otherTop
			val otherNewTop = if (forward != null) top else otherTop + height + itemSpacingPx
			itemBounds[id] = ownTop to height
			itemBounds[neighbour.id] = otherNewTop to otherHeight
			slideFrom(neighbour.id, otherNewTop - otherTop)
		}
	}

	fun endDrag(id: String) {
		if (draggingId != id) return
		draggingId = null
		val slot = itemBounds[id]?.first ?: return
		settlingId = id
		val offset = slide(id)
		slideScope.launch {
			offset.snapTo(dragTop - slot)
			offset.animateTo(0f, tween(Motion.Fold, easing = FastOutSlowInEasing))
			if (settlingId == id) settlingId = null
		}
	}

	val hasOpenModel = state.previewModel != null
	val activeAppSection = viewModel.activeAppSection
	val workflowPages = viewModel.openWorkflowPages
	val workflowEntries = remember { AppPage.entries.filter { it != AppPage.START } }

	Column(modifier.fillMaxSize().background(LocalToolColors.current.windowBackground)) {
		RailTopBar(
			projectsActive = activeAppSection == StartSection.RECENT,
			compact = compact,
			onSelectProjects = { viewModel.toggleStartSection(StartSection.RECENT) },
			onToggleExpanded = onToggleExpanded,
		)
		Column(
			modifier = Modifier
				.weight(1f)
				.fillMaxWidth()
				.verticalScroll(rememberScrollState())
				.padding(top = 2.dp, bottom = 6.dp),
			verticalArrangement = Arrangement.spacedBy(itemSpacing),
		) {
			if (hasOpenModel) {
				RailDivider(compact = compact)
				if (!compact) {
					Text(
						text = tr("workspace.tabs.title"),
						style = LocalToolTypography.current.caption.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
						color = LocalToolColors.current.textMuted,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.padding(start = 9.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
					)
				}
				val pageShown = activePage != null
				state.workspaces.forEachIndexed { index, item ->
					key(item.id) {
						val dragging = draggingId == item.id
						RailWorkspaceItem(
							workspace = item,
							isActive = !pageShown && item.id == state.activeWorkspaceId,
							compact = compact,
							canClose = state.workspaces.size > 1,
							canCloseBelow = index < state.workspaces.lastIndex,
							onSelect = { viewModel.setActiveWorkspace(item.id) },
							onClose = { viewModel.closeWorkspace(item.id) },
							onCloseOthers = { viewModel.closeOtherWorkspaces(item.id) },
							onCloseBelow = { viewModel.closeWorkspacesToRight(item.id) },
							onRename = { viewModel.renameWorkspace(item.id, it) },
							onDuplicate = { viewModel.duplicateWorkspace(item.id) },
							onExpand = onExpand,
							onDragStart = {
								val slot = itemBounds[item.id]?.first ?: 0f
								dragPointerTop = slot + slide(item.id).value
								dragTop = dragPointerTop
								settlingId = null
								draggingId = item.id
							},
							onDrag = { dragItem(item.id, it) },
							onDragEnd = { endDrag(item.id) },
							modifier = Modifier
								.onGloballyPositioned {
									val next = it.positionInParent().y to it.size.height.toFloat()
									if (itemBounds[item.id] != next) itemBounds[item.id] = next
								}
								.zIndex(if (dragging || settlingId == item.id) 1f else 0f)
								.graphicsLayer {
									translationY = if (dragging) dragTop - (itemBounds[item.id]?.first ?: dragTop) else slide(item.id).value
								},
						)
						DisposableEffect(Unit) {
							onDispose {
								itemBounds.remove(item.id)
								itemSlides.remove(item.id)
							}
						}
					}
				}
				RailNewWorkspaceButton(compact = compact, onCreate = { viewModel.addWorkspace(it) })
			}
			AnimatedVisibility(
				visible = workflowPages.isNotEmpty(),
				enter = fadeIn(tween(Motion.Fade, delayMillis = Motion.Instant)) +
					expandVertically(tween(Motion.Expand), expandFrom = Alignment.Top),
				exit = fadeOut(tween(Motion.Instant)) +
					shrinkVertically(tween(Motion.Expand), shrinkTowards = Alignment.Top),
			) {
				RailDivider(compact = compact)
			}
			workflowEntries.forEach { page ->
				AnimatedVisibility(
					visible = page in workflowPages,
					enter = fadeIn(tween(Motion.Fade, delayMillis = Motion.Instant)) +
						expandVertically(tween(Motion.Expand), expandFrom = Alignment.Top),
					exit = fadeOut(tween(Motion.Instant)) +
						shrinkVertically(tween(Motion.Expand), shrinkTowards = Alignment.Top),
				) {
					RailPageItem(
						page = page,
						isActive = activePage == page,
						compact = compact,
						progress = if (page == AppPage.TEXTURE_ENHANCE) enhanceProgress else null,
						onSelect = { viewModel.showPage(page) },
						onClose = { viewModel.closePage(page) },
					)
				}
			}
		}
		if (hasOpenModel && activePage == null) {
			RailWindowMenuFooter(
				state = state,
				viewModel = viewModel,
				layoutModules = layoutModules,
				compact = compact,
				onResetLayout = onResetLayout,
			)
		}
		RailSystemFooter(
			activeSection = activeAppSection,
			settingsShortcut = state.keymap.labelFor(ShortcutAction.OPEN_SETTINGS),
			compact = compact,
			onSelectSection = { viewModel.toggleStartSection(it) },
		)
	}
}

@Composable
private fun RailDivider(compact: Boolean) {
	Box(
		Modifier.fillMaxWidth()
			.padding(horizontal = if (compact) 7.dp else 8.dp, vertical = 4.dp)
			.height(0.5.dp)
			.background(LocalToolColors.current.divider.copy(alpha = 0.65f)),
	)
}

@Composable
private fun RailTopBar(
	projectsActive: Boolean,
	compact: Boolean,
	onSelectProjects: () -> Unit,
	onToggleExpanded: () -> Unit,
) {
	val colors = LocalToolColors.current
	val toggleInteraction = remember { MutableInteractionSource() }
	val toggleHovered by toggleInteraction.collectIsHoveredAsState()
	val tip = tr(if (compact) "workspace.tabs.expand" else "workspace.tabs.collapse")

	if (compact) {
		Column(
			Modifier.fillMaxWidth().padding(top = 2.dp),
			verticalArrangement = Arrangement.spacedBy(2.dp),
		) {
			Box(Modifier.fillMaxWidth().height(26.dp), contentAlignment = Alignment.Center) {
				BarTooltip(tip) {
					Box(
						Modifier.size(22.dp)
							.clip(RoundedCornerShape(Corners.Control))
							.background(if (toggleHovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
							.hoverable(toggleInteraction)
							.clickable(interactionSource = toggleInteraction, indication = null, onClick = onToggleExpanded)
							.handCursor(),
						contentAlignment = Alignment.Center,
					) {
						RailToggleIcon(collapsed = true, tint = if (toggleHovered) colors.textPrimary else colors.textMuted)
					}
				}
			}
			RailAppEntry(
				label = tr("start.nav.recent"),
				isActive = projectsActive,
				compact = true,
				shortcut = null,
				onClick = onSelectProjects,
			) { IconFolder(Modifier.size(13.dp), it) }
		}
		return
	}

	Row(
		modifier = Modifier.fillMaxWidth().height(28.dp).padding(start = 2.dp, end = 2.dp, top = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(2.dp),
	) {
		Box(Modifier.weight(1f)) {
			RailAppEntry(
				label = tr("start.nav.recent"),
				isActive = projectsActive,
				compact = false,
				shortcut = null,
				onClick = onSelectProjects,
			) { IconFolder(Modifier.size(13.dp), it) }
		}
		BarTooltip(tip) {
			Box(
				Modifier.size(22.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(if (toggleHovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
					.hoverable(toggleInteraction)
					.clickable(interactionSource = toggleInteraction, indication = null, onClick = onToggleExpanded)
					.handCursor(),
				contentAlignment = Alignment.Center,
			) {
				RailToggleIcon(collapsed = false, tint = if (toggleHovered) colors.textPrimary else colors.textMuted)
			}
		}
	}
}

@Composable
private fun RailSystemFooter(
	activeSection: StartSection?,
	settingsShortcut: String?,
	compact: Boolean,
	onSelectSection: (StartSection) -> Unit,
) {
	Column(
		Modifier.fillMaxWidth().padding(bottom = 4.dp),
		verticalArrangement = Arrangement.spacedBy(2.dp),
	) {
		RailDivider(compact = compact)
		RailAppEntry(
			label = tr("page.settings"),
			isActive = activeSection == StartSection.SETTINGS,
			compact = compact,
			shortcut = settingsShortcut,
			onClick = { onSelectSection(StartSection.SETTINGS) },
		) { SettingsIcon(it, Modifier.size(if (compact) 16.dp else 15.dp)) }
	}
}

@Composable
private fun RailAppEntry(
	label: String,
	isActive: Boolean,
	compact: Boolean,
	shortcut: String?,
	onClick: () -> Unit,
	icon: @Composable (Color) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val bg = when {
		isActive -> colors.controlBackground
		hovered -> colors.controlHover.copy(alpha = 0.6f)
		else -> Color.Transparent
	}
	val iconTint = if (isActive) colors.accent else if (hovered) colors.textPrimary else colors.textMuted
	if (compact) {
		val tip = buildString {
			append(label)
			if (!shortcut.isNullOrBlank()) append("  ($shortcut)")
		}
		BarTooltip(tip) {
			Box(
				Modifier.fillMaxWidth().height(26.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(bg)
					.hoverable(interaction)
					.clickable(interactionSource = interaction, indication = null, onClick = onClick)
					.handCursor(),
				contentAlignment = Alignment.Center,
			) {
				icon(iconTint)
			}
		}
		return
	}
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(26.dp)
			.clip(RoundedCornerShape(Corners.Control))
			.background(bg)
			.hoverable(interaction)
			.clickable(interactionSource = interaction, indication = null, onClick = onClick)
			.handCursor()
			.padding(start = 8.dp, end = 6.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
			icon(iconTint)
		}
		Spacer(Modifier.width(7.dp))
		Text(
			text = label,
			style = typography.body.copy(fontSize = 11.5.sp, fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal),
			color = if (isActive || hovered) colors.textPrimary else colors.textMuted,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (!shortcut.isNullOrBlank()) {
			Spacer(Modifier.width(4.dp))
			Text(
				text = shortcut,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = colors.textMuted.copy(alpha = 0.75f),
				maxLines = 1,
			)
		}
	}
}

@Composable
private fun RailPageItem(
	page: AppPage,
	isActive: Boolean,
	compact: Boolean,
	progress: Float? = null,
	onSelect: () -> Unit,
	onClose: (() -> Unit)?,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val bg = when {
		isActive -> colors.controlBackground
		hovered -> colors.controlHover.copy(alpha = 0.6f)
		else -> Color.Transparent
	}
	val iconTint = if (isActive) colors.accent else colors.textMuted
	if (compact) {
		val tooltipText = if (progress != null) "${pageTitle(page)} (${(progress * 100f).roundToInt()}%)" else pageTitle(page)
		BarTooltip(tooltipText) {
			Box(
				Modifier.fillMaxWidth().height(26.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(bg)
					.hoverable(interaction)
					.clickable(interactionSource = interaction, indication = null, onClick = onSelect)
					.handCursor(),
				contentAlignment = Alignment.Center,
			) {
				if (progress != null) {
					Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
						Canvas(Modifier.fillMaxSize()) {
							val stroke = 1.8.dp.toPx()
							val inset = stroke / 2f
							val arcSize = Size(size.width - stroke, size.height - stroke)
							drawArc(
								color = colors.border.copy(alpha = 0.6f),
								startAngle = 0f,
								sweepAngle = 360f,
								useCenter = false,
								topLeft = Offset(inset, inset),
								size = arcSize,
								style = Stroke(width = stroke, cap = StrokeCap.Round),
							)
							drawArc(
								color = colors.accent,
								startAngle = -90f,
								sweepAngle = 360f * progress.coerceIn(0f, 1f),
								useCenter = false,
								topLeft = Offset(inset, inset),
								size = arcSize,
								style = Stroke(width = stroke, cap = StrokeCap.Round),
							)
						}
						PageIcon(page, iconTint, Modifier.size(11.dp))
					}
				} else {
					PageIcon(page, iconTint, Modifier.size(13.dp))
				}
			}
		}
		return
	}

	val showClose = onClose != null && (hovered || isActive)
	Box(
		Modifier.fillMaxWidth().height(if (progress != null) 28.dp else 26.dp)
			.clip(RoundedCornerShape(Corners.Control))
			.background(bg)
			.hoverable(interaction)
			.clickable(interactionSource = interaction, indication = null, onClick = onSelect)
			.handCursor(),
	) {
		Row(
			Modifier.fillMaxSize().padding(start = 8.dp, end = 5.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
				PageIcon(page, iconTint, Modifier.size(13.dp))
			}
			Spacer(Modifier.width(7.dp))
			Text(
				text = pageTitle(page),
				style = typography.body.copy(fontSize = 11.5.sp, fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal),
				color = if (isActive) colors.textPrimary else colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			if (progress != null) {
				Spacer(Modifier.width(4.dp))
				Text(
					text = "${(progress * 100f).roundToInt()}%",
					style = typography.monoSmall.copy(fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold),
					color = colors.accent,
					maxLines = 1,
				)
			}
			if (showClose) {
				Spacer(Modifier.width(4.dp))
				val closeInteraction = remember { MutableInteractionSource() }
				val closeHovered by closeInteraction.collectIsHoveredAsState()
				Box(
					Modifier.size(16.dp).clip(RoundedCornerShape(3.dp))
						.background(if (closeHovered) colors.controlHover else Color.Transparent)
						.hoverable(closeInteraction)
						.clickable(interactionSource = closeInteraction, indication = null, onClick = onClose)
						.handCursor(),
					contentAlignment = Alignment.Center,
				) {
					IconClose(Modifier.size(7.dp), if (closeHovered) colors.textPrimary else colors.textMuted)
				}
			}
		}
		if (progress != null) {
			Box(
				Modifier
					.align(Alignment.BottomCenter)
					.fillMaxWidth()
					.height(2.dp)
					.background(colors.border.copy(alpha = 0.45f)),
			) {
				Box(
					Modifier
						.fillMaxHeight()
						.fillMaxWidth(progress.coerceIn(0f, 1f))
						.background(colors.accent),
				)
			}
		}
	}
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RailWorkspaceItem(
	workspace: EditorWorkspace,
	isActive: Boolean,
	compact: Boolean,
	canClose: Boolean,
	canCloseBelow: Boolean,
	onSelect: () -> Unit,
	onClose: () -> Unit,
	onCloseOthers: () -> Unit,
	onCloseBelow: () -> Unit,
	onRename: (String) -> Unit,
	onDuplicate: () -> Unit,
	onExpand: () -> Unit,
	onDragStart: () -> Unit,
	onDrag: (Float) -> Unit,
	onDragEnd: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interaction = remember(workspace.id) { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	var showMenu by remember(workspace.id) { mutableStateOf(false) }
	var renaming by remember(workspace.id) { mutableStateOf(false) }
	val draftState = remember(workspace.id) { TextFieldState(initialText = workspace.displayName()) }
	var renameArmed by remember(workspace.id) { mutableStateOf(false) }
	val focusRequester = remember(workspace.id) { FocusRequester() }
	val currentOnDragStart by rememberUpdatedState(onDragStart)
	val currentOnDrag by rememberUpdatedState(onDrag)
	val currentOnDragEnd by rememberUpdatedState(onDragEnd)

	val bg = when {
		isActive -> colors.controlBackground
		hovered -> colors.controlHover.copy(alpha = 0.6f)
		else -> Color.Transparent
	}
	val iconTint = if (isActive) colors.textPrimary else colors.textMuted

	val pointerAndDrag = Modifier
		.onPointerEvent(PointerEventType.Press, pass = PointerEventPass.Initial) { event ->
			when {
				event.button == PointerButton.Secondary -> {
					showMenu = true
					event.changes.forEach { it.consume() }
				}
				event.button == PointerButton.Tertiary && !renaming -> {
					if (canClose) onClose()
					event.changes.forEach { it.consume() }
				}
			}
		}
		.pointerInput(workspace.id, renaming) {
			if (renaming) return@pointerInput
			detectVerticalDragGestures(
				onDragStart = { currentOnDragStart() },
				onDragEnd = { currentOnDragEnd() },
				onDragCancel = { currentOnDragEnd() },
			) { change, amount ->
				change.consume()
				currentOnDrag(amount)
			}
		}

	Box(modifier.fillMaxWidth()) {
		if (compact) {
			BarTooltip(workspace.displayName()) {
				Box(
					Modifier.fillMaxWidth().height(26.dp)
						.clip(RoundedCornerShape(Corners.Control))
						.background(bg)
						.then(pointerAndDrag)
						.hoverable(interaction)
						.clickable(interactionSource = interaction, indication = null, onClick = onSelect)
						.handCursor(),
					contentAlignment = Alignment.Center,
				) {
					WorkspacePresetIcon(workspace.preset, tint = iconTint, modifier = Modifier.size(13.dp))
				}
			}
		} else {
			Row(
				Modifier.fillMaxWidth().height(26.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(bg)
					.then(pointerAndDrag)
					.hoverable(interaction)
					.selectOrOpen(!renaming, onSelect) {
						draftState.setTextAndSelectAll(workspace.displayName())
						renaming = true
					}
					.handCursor()
					.padding(start = 8.dp, end = 5.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
					WorkspacePresetIcon(workspace.preset, tint = iconTint, modifier = Modifier.size(13.dp))
				}
				Spacer(Modifier.width(7.dp))
				if (renaming && isActive) {
					BasicTextField(
						state = draftState,
						lineLimits = TextFieldLineLimits.SingleLine,
						textStyle = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = colors.textPrimary),
						cursorBrush = SolidColor(colors.accent),
						modifier = Modifier
							.weight(1f)
							.focusRequester(focusRequester)
							.onFocusChanged { focus ->
								if (renameArmed && !focus.isFocused) {
									renameArmed = false
									renaming = false
									onRename(draftState.text.toString())
								}
							}
							.onPreviewKeyEvent { event ->
								if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
								when (event.key) {
									Key.Enter -> {
										renameArmed = false
										renaming = false
										onRename(draftState.text.toString())
										true
									}
									Key.Escape -> {
										renameArmed = false
										renaming = false
										draftState.setTextAndSelectAll(workspace.displayName())
										true
									}
									else -> false
								}
							},
					)
					LaunchedEffect(renaming, compact) {
						if (renaming && !compact) {
							focusRequester.requestFocus()
							renameArmed = true
						}
					}
				} else {
					Text(
						text = workspace.displayName(),
						style = typography.body.copy(
							fontSize = 11.5.sp,
							fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
						),
						color = if (isActive) colors.textPrimary else colors.textMuted,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.weight(1f),
					)
				}
				if (canClose && (isActive || hovered) && !renaming) {
					Spacer(Modifier.width(3.dp))
					val closeInteraction = remember { MutableInteractionSource() }
					val closeHovered by closeInteraction.collectIsHoveredAsState()
					Box(
						Modifier.size(16.dp).clip(RoundedCornerShape(3.dp))
							.background(if (closeHovered) colors.controlHover else Color.Transparent)
							.hoverable(closeInteraction)
							.clickable(interactionSource = closeInteraction, indication = null, onClick = onClose)
							.handCursor(),
						contentAlignment = Alignment.Center,
					) {
						IconClose(Modifier.size(7.dp), if (closeHovered) colors.textPrimary else iconTint)
					}
				}
			}
		}

		WorkspaceContextMenuPopup(
			expanded = showMenu,
			title = workspace.displayName(),
			canClose = canClose,
			canCloseTrailing = canCloseBelow,
			closeTrailingLabelKey = "workspace.closeBelow",
			onDismiss = { showMenu = false },
			onRename = {
				onSelect()
				if (compact) onExpand()
				draftState.setTextAndSelectAll(workspace.displayName())
				renaming = true
			},
			onDuplicate = onDuplicate,
			onClose = onClose,
			onCloseOthers = onCloseOthers,
			onCloseTrailing = onCloseBelow,
		)
	}
}

@Composable
private fun RailNewWorkspaceButton(compact: Boolean, onCreate: (WorkspacePreset) -> Unit) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var expanded by remember { mutableStateOf(false) }
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()

	Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
		if (compact) {
			BarTooltip(tr("workspace.new")) {
				Box(
					Modifier.fillMaxWidth().height(26.dp)
						.clip(RoundedCornerShape(Corners.Control))
						.background(if (hovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
						.hoverable(interaction)
						.clickable(interactionSource = interaction, indication = null) { expanded = true }
						.handCursor(),
					contentAlignment = Alignment.Center,
				) {
					IconAdd(Modifier.size(12.dp), if (hovered) colors.textPrimary else colors.textMuted)
				}
			}
		} else {
			Row(
				Modifier.fillMaxWidth().height(26.dp)
					.clip(RoundedCornerShape(Corners.Control))
					.background(if (hovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
					.hoverable(interaction)
					.clickable(interactionSource = interaction, indication = null) { expanded = true }
					.handCursor()
					.padding(start = 9.dp, end = 6.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
					IconAdd(Modifier.size(11.dp), if (hovered) colors.textPrimary else colors.textMuted)
				}
				Spacer(Modifier.width(7.dp))
				Text(
					text = tr("workspace.new"),
					style = typography.body.copy(fontSize = 11.sp),
					color = if (hovered) colors.textPrimary else colors.textMuted,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
		}
		NewWorkspaceMenu(expanded = expanded, onDismissRequest = { expanded = false }, onCreate = onCreate)
	}
}

@Composable
private fun RailWindowMenuFooter(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	layoutModules: Set<String>,
	compact: Boolean,
	onResetLayout: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var showWindowMenu by remember { mutableStateOf(false) }
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()

	Column(Modifier.fillMaxWidth().padding(bottom = 2.dp)) {
		Box(
			Modifier.fillMaxWidth()
				.padding(horizontal = if (compact) 7.dp else 8.dp)
				.height(0.5.dp)
				.background(colors.divider.copy(alpha = 0.5f)),
		)
		Spacer(Modifier.height(4.dp))
		Box(Modifier.fillMaxWidth()) {
			if (compact) {
				Box(Modifier.fillMaxWidth().height(26.dp), contentAlignment = Alignment.Center) {
					BarTooltip(tr("workspace.windows")) {
						Box(
							Modifier.size(24.dp)
								.clip(RoundedCornerShape(Corners.Control))
								.background(if (hovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
								.hoverable(interaction)
								.clickable(interactionSource = interaction, indication = null) { showWindowMenu = true }
								.handCursor(),
							contentAlignment = Alignment.Center,
						) {
							WindowModulesIcon(if (hovered) colors.textPrimary else colors.textMuted)
						}
					}
				}
			} else {
				Row(
					modifier = Modifier
						.fillMaxWidth()
						.height(26.dp)
						.clip(RoundedCornerShape(Corners.Control))
						.background(if (hovered) colors.controlHover.copy(alpha = 0.6f) else Color.Transparent)
						.hoverable(interaction)
						.clickable(interactionSource = interaction, indication = null) { showWindowMenu = true }
						.handCursor()
						.padding(start = 9.dp, end = 6.dp),
					verticalAlignment = Alignment.CenterVertically,
				) {
					Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
						WindowModulesIcon(if (hovered) colors.textPrimary else colors.textMuted)
					}
					Spacer(Modifier.width(7.dp))
					Text(
						text = tr("workspace.windows"),
						style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
						color = if (hovered) colors.textPrimary else colors.textMuted,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						modifier = Modifier.weight(1f),
					)
					IconChevron(
						expanded = true,
						modifier = Modifier.size(9.dp),
						tint = if (hovered) colors.textPrimary else colors.textMuted,
					)
				}
			}
			TabStripDropdown(expanded = showWindowMenu, onDismissRequest = { showWindowMenu = false }) {
				WindowModulesMenuContent(
					state = state,
					viewModel = viewModel,
					layoutModules = layoutModules,
					onResetLayout = onResetLayout,
					onDismiss = { showWindowMenu = false },
				)
			}
		}
	}
}

/** Sidebar toggle icon: a framed panel with a left rail divider and a directional chevron. */
@Composable
private fun RailToggleIcon(collapsed: Boolean, tint: Color, modifier: Modifier = Modifier.size(13.dp)) {
	GridIcon(modifier, tint) {
		panel(2.0f, 3.0f, 14.0f, 12.0f, 1.5f)
		line(6.4f, 3.0f, 6.4f, 15.0f, ICON_FINE)
		if (collapsed) {
			chevron(12.2f, 9.0f, 1f, 0f, 2.2f, ICON_FINE)
		} else {
			chevron(10.2f, 9.0f, -1f, 0f, 2.2f, ICON_FINE)
		}
	}
}

/** Dock layout grid icon for the Window modules menu in the rail footer. */
@Composable
private fun WindowModulesIcon(tint: Color, modifier: Modifier = Modifier.size(13.dp)) {
	GridIcon(modifier, tint) {
		panel(2.0f, 2.6f, 14.0f, 12.8f, 1.5f)
		line(7.0f, 2.6f, 7.0f, 15.4f, ICON_FINE)
		line(7.0f, 9.0f, 16.0f, 9.0f, ICON_FINE)
	}
}
