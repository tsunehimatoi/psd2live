/** Shared chrome, folder/name rows, link/ring slots, divider sizing, and context menus for the parameter panel. */
package io.github.psd2live.ui.views

import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.ColorPickerPopupContent
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconLock
import io.github.psd2live.ui.components.IconManualEdits
import io.github.psd2live.ui.components.IconParameterLink
import io.github.psd2live.ui.components.IconParameterRing
import io.github.psd2live.ui.components.IconPhysics
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconTrash
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.views.tooloptions.CascadingContextMenu
import io.github.psd2live.ui.views.tooloptions.ContextMenuPopup
import io.github.psd2live.ui.views.tooloptions.contextMenuItems
import io.github.psd2live.ui.views.tooloptions.invokeMenuAction
import io.github.psd2live.util.runQuietly
import io.github.psd2live.rig.model.ParameterLabelColor
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.rig.edit.materializedParameterTree
import io.github.psd2live.rig.model.Parameter
import io.github.psd2live.rig.model.ParameterNode
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.theme.HandPointer

internal data class ParameterPhysicsStatus(
	val outputs: Set<String> = emptySet(),
	val controlled: Set<String> = emptySet(),
)

internal val LocalParameterPhysicsStatus = compositionLocalOf { ParameterPhysicsStatus() }

/**
 * Puts input focus back on the parameter panel after a menu row has run, so a popped menu does not leave focus with
 * its dismissed popup (the canvas asks for its own focus the same way). Provided by [ParametersListView].
 */
internal val LocalParameterPanelFocus = compositionLocalOf<() -> Unit> { {} }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ParameterFolderRow(
	row: ParameterPanelRow.Folder,
	renaming: Boolean,
	renameDraft: String,
	onRenameDraft: (String) -> Unit,
	onStartRename: () -> Unit,
	onCommitRename: () -> Unit,
	onCancelRename: () -> Unit,
	onToggle: () -> Unit,
	onDelete: () -> Unit,
	onNewChildParameter: () -> Unit,
	onNewChildFolder: () -> Unit,
	onLabelColor: (ParameterLabelColor) -> Unit,
	canCreateParameter: Boolean,
	menuOpen: Boolean,
	menuOffset: Offset,
	onMenuOpenChange: (Boolean, Offset?) -> Unit,
	onDragPress: (localPos: Offset, rowCoords: LayoutCoordinates) -> Unit,
	showParameterTools: Boolean = true,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val interactionSource = remember { MutableInteractionSource() }
	val isHovered by interactionSource.collectIsHoveredAsState()
	val rowCoords = remember { LayoutCoordsBox() }
	val renameFocus = remember { FocusRequester() }
	var customColorOpen by remember { mutableStateOf(false) }
	var customDraftArgb by remember { mutableStateOf(0xFFB3D4FF.toInt()) }
	val density = LocalDensity.current
	LaunchedEffect(renaming) {
		if (renaming) runQuietly { renameFocus.requestFocus() }
	}
	val labelArgb = row.group.labelColor.displayArgb()
	val labelTint = labelArgb?.let { Color(it).copy(alpha = if (isHovered) 0.34f else 0.20f) }
	val folderIconTint = labelArgb?.let { Color(it) } ?: colors.accent

	Row(
		modifier = Modifier
			.fillMaxWidth()
			.onGloballyPositioned { rowCoords.value = it }
			.background(
				labelTint
					?: when {
						isHovered -> colors.controlHover.copy(alpha = 0.55f)
						else -> colors.panelElevated.copy(alpha = 0.55f)
					},
			)
			.hoverable(interactionSource)
			.onPointerEvent(PointerEventType.Press) { event ->
				if (event.button == PointerButton.Secondary) {
					val clickPos = event.changes.firstOrNull()?.position ?: Offset.Zero
					onMenuOpenChange(true, clickPos)
					event.changes.firstOrNull()?.consume()
				}
			}
			.then(
				if (!renaming) {
					Modifier
						.handCursor()
						.clickable(
							interactionSource = interactionSource,
							indication = null,
							onClick = onToggle,
						)
				} else Modifier,
			)
			.padding(start = (4 + row.depth * ParamRowDepthIndent).dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		IconChevron(expanded = row.open, tint = colors.textMuted, modifier = Modifier.size(10.dp))
		Spacer(Modifier.width(4.dp))
		IconFolder(tint = folderIconTint, modifier = Modifier.size(12.dp))
		Spacer(Modifier.width(4.dp))
		if (renaming) {
			CompactTextField(
				value = renameDraft,
				onValueChange = onRenameDraft,
				modifier = Modifier
					.weight(1f)
					.focusRequester(renameFocus)
					.onPreviewKeyEvent { event ->
						if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
							onCancelRename()
							true
						} else {
							false
						}
					},
				height = 20.dp,
				selectAllOnFocus = true,
				endEditOnSettle = false,
				onCommit = onCommitRename,
				onFocusLost = onCommitRename,
			)
		} else {
			Text(
				text = row.group.name,
				style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
		}
		ParameterDragHandle(onDragPress = onDragPress, rowCoords = rowCoords)
	}

	ContextMenuPopup(
		expanded = menuOpen,
		press = menuOffset,
		onDismissRequest = { onMenuOpenChange(false, null) },
		width = 220.dp,
	) {
		section(row.group.name)
		action(tr("parameters.renameFolder"), icon = { IconManualEdits(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onStartRename() })
		if (showParameterTools && canCreateParameter) {
			action(tr("parameters.newChildParameter"), icon = { IconAdd(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onNewChildParameter() })
		}
		action(tr("parameters.newChildFolder"), icon = { IconFolder(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onNewChildFolder() })
		if (showParameterTools) {
			divider()
			submenu(id = "labelColor", label = tr("parameters.labelColor"), submenuWidth = 196.dp) {
				section(tr("parameters.labelColor"))
				row(highlight = false) {
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.padding(horizontal = 8.dp, vertical = 4.dp),
						horizontalArrangement = Arrangement.spacedBy(4.dp),
						verticalAlignment = Alignment.CenterVertically,
					) {
						ParameterLabelSwatch(
							fill = Color.Transparent,
							border = colors.border,
							selected = row.group.labelColor is ParameterLabelColor.None,
							onClick = {
								onLabelColor(ParameterLabelColor.None)
								onMenuOpenChange(false, null)
							},
						)
						for (kind in ParameterLabelColor.Preset.Kind.entries) {
							val selected = (row.group.labelColor as? ParameterLabelColor.Preset)?.kind == kind
							ParameterLabelSwatch(
								fill = Color(kind.swatchArgb),
								border = if (selected) colors.accent else colors.border.copy(alpha = 0.5f),
								selected = selected,
								onClick = {
									onLabelColor(ParameterLabelColor.Preset(kind))
									onMenuOpenChange(false, null)
								},
							)
						}
					}
				}
				action(
					label = tr("parameters.labelColorCustom"),
					selected = row.group.labelColor is ParameterLabelColor.Custom,
					onClick = {
						customDraftArgb = labelArgb ?: 0xFFB3D4FF.toInt()
						onMenuOpenChange(false, null)
						customColorOpen = true
					},
				)
			}
		}
		divider()
		action(tr("parameters.deleteFolder"), danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }, onClick = { onMenuOpenChange(false, null); onDelete() })
	}

	if (customColorOpen) {
		Popup(
			alignment = Alignment.TopStart,
			offset = IntOffset(0, with(density) { 24.dp.roundToPx() }),
			onDismissRequest = {
				onLabelColor(ParameterLabelColor.Custom(customDraftArgb or 0xFF000000.toInt()))
				customColorOpen = false
			},
			properties = PopupProperties(focusable = true),
		) {
			ColorPickerPopupContent(
				initialColor = customDraftArgb and 0x00FFFFFF,
				sampledColor = null,
				onColorChanged = { rgb ->
					customDraftArgb = rgb or 0xFF000000.toInt()
				},
				onDismiss = {
					onLabelColor(ParameterLabelColor.Custom(customDraftArgb or 0xFF000000.toInt()))
					customColorOpen = false
				},
			)
		}
	}
}

@Composable
internal fun ParameterLabelSwatch(
	fill: Color,
	border: Color,
	selected: Boolean,
	onClick: () -> Unit,
) {
	Box(
		modifier = Modifier
			.size(16.dp)
			.background(fill, RoundedCornerShape(3.dp))
			.border(
				BorderStroke(if (selected) 1.5.dp else 1.dp, border),
				RoundedCornerShape(3.dp),
			)
			.clickable(onClick = onClick)
			.handCursor(),
	)
}

/** Cubism-style single-line name (no id clutter). */
@Composable
internal fun ParameterName(param: Parameter, locked: Boolean = false, modifier: Modifier = Modifier) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val controlled = param.id.raw in LocalParameterPhysicsStatus.current.controlled
	Text(
		text = param.name,
		style = typography.body.copy(
			fontSize = 11.sp,
			fontWeight = if (locked) FontWeight.SemiBold else FontWeight.Normal,
		),
		color = if (controlled) colors.textDisabled else if (locked) colors.accent else colors.textPrimary,
		maxLines = 1,
		overflow = TextOverflow.Ellipsis,
		modifier = modifier,
	)
}

internal val ParamRowLinkWidth = 12.dp

internal val ParamRowLinkSpacer = 1.dp

internal val ParamRowNameWidth = AppSettings.DEFAULT_PARAMETER_NAME_WIDTH.dp

internal val ParamRowNameWidthRange = 24.dp..240.dp

internal val ParamRowDividerWidth = 7.dp

internal val ParamRowInputWidth = 44.dp

internal val ParamRowInputSpacer = 2.dp

internal val ParamRowResetWidth = 14.dp

internal val ParamRowHandleWidth = 14.dp

internal val ParamRowDepthIndent = 8

/** Where the name column starts in a depth-0 row: row padding, then the link slot. */
internal val ParamRowNameStart = 2.dp + ParamRowLinkWidth + ParamRowLinkSpacer

/** What a row keeps beside its name and track: the divider, the value box, its reset and the drag handle. */
internal val ParamRowFixedWidth = ParamRowDividerWidth + ParamRowInputWidth + ParamRowInputSpacer + ParamRowResetWidth + ParamRowHandleWidth

/** A track narrower than this is hard to aim at; the name column gives way to keep it. */
internal val ParamTrackMinWidth = 48.dp

internal val ParamListScrollbarWidth = 6.dp

/**
 * The narrowest parameters panel that still shows a usable track beside the shortest name column. The rows of
 * [folderDepth] nested folders are indented as many times, and the column is that much wider for the names in them.
 */
internal fun parametersPanelMinWidth(folderDepth: Int): Dp =
	ParamRowNameStart + ParamRowNameWidthRange.start + (folderDepth * ParamRowDepthIndent).dp + ParamRowFixedWidth +
		ParamTrackMinWidth + ParamListScrollbarWidth

/** How many folders deep the parameters of [puppet] go, whether or not the folders are open. */
internal fun parameterFolderDepth(puppet: PuppetModel?): Int {
	/** Null without a parameter below. */
	fun depth(nodes: List<ParameterNode>): Int? = nodes.mapNotNull { if (it is ParameterNode.Group) depth(it.children)?.plus(1) else 0 }.maxOrNull()
	return puppet?.let { depth(it.materializedParameterTree()) } ?: 0
}

internal val ParamTrackInsetHorizontal = 6.dp

internal val ParamPadInsetVertical = 14.dp

internal val ParamKeyRadius = 2.8.dp

internal val ParamThumbRadius = 4.8.dp

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ParameterLinkSlot(
	linked: Boolean,
	enabled: Boolean,
	tooltip: String,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
	tall: Boolean = false,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val content = @Composable {
		Box(
			modifier = modifier
				.size(width = ParamRowLinkWidth, height = if (tall) 36.dp else 16.dp)
				.hoverable(interaction)
				.clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
				.pointerHoverIcon(
					if (enabled) HandPointer
					else PointerIcon.Default,
				),
			contentAlignment = Alignment.Center,
		) {
			IconParameterLink(
				linked = linked,
				modifier = Modifier.size(width = 12.dp, height = if (tall) 24.dp else 16.dp),
				tint = when {
					!enabled -> colors.textDisabled.copy(alpha = 0.35f)
					linked -> if (hovered) colors.accentHover else colors.accent
					else -> if (hovered) colors.textPrimary else colors.textMuted.copy(alpha = 0.72f)
				},
			)
		}
	}
	TooltipArea(
		tooltip = { ParameterTooltip(tooltip) },
		delayMillis = Motion.TooltipDelay,
	) { content() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ParameterRingToggleSlot(
	active: Boolean,
	onClick: () -> Unit,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val interaction = remember { MutableInteractionSource() }
	val hovered by interaction.collectIsHoveredAsState()
	val tooltip = tr(if (active) "parameters.ringModeDisableTooltip" else "parameters.ringModeEnableTooltip")
	TooltipArea(
		tooltip = { ParameterTooltip(tooltip) },
		delayMillis = Motion.TooltipDelay,
	) {
		Box(
			modifier = modifier
				.size(width = ParamRowLinkWidth, height = 16.dp)
				.hoverable(interaction)
				.clickable(interactionSource = interaction, indication = null, onClick = onClick)
				.pointerHoverIcon(HandPointer),
			contentAlignment = Alignment.Center,
		) {
			IconParameterRing(
				active = active,
				modifier = Modifier.size(12.dp),
				tint = when {
					active -> colors.paramRepeatThumb
					hovered -> colors.textPrimary
					else -> colors.textMuted.copy(alpha = 0.78f)
				},
			)
		}
	}
}

@Composable
internal fun ParameterTooltip(text: String) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	// A popup has its own layout root. Its text must not register with a SelectionContainer in the owner window.
	androidx.compose.foundation.text.selection.DisableSelection {
		Surface(
			color = colors.panelElevated,
			shape = RoundedCornerShape(3.dp),
			border = BorderStroke(1.dp, colors.border),
			elevation = 4.dp,
		) {
			Text(
				text = text,
				style = typography.caption.copy(fontSize = 10.sp),
				color = colors.textPrimary,
				modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
			)
		}
	}
}

/**
 * The name column: the [width] set for it at depth 0 (deeper rows are narrower by their indent so the divider lines
 * up), which a narrow panel takes from, down to [min], before the tracks lose their usable width.
 */
internal data class ParameterNameColumn(val width: Dp, val min: Dp) {
	/** The width shown in rows [rowWidth] wide. */
	fun widthIn(rowWidth: Dp): Dp =
		minOf(width, maxOf(min, rowWidth - ParamRowNameStart - ParamRowFixedWidth - ParamTrackMinWidth))
}

/** A press on the name divider at [x]: the name column's width as shown, and as set for a panel with room for it. */
internal class NameDividerDrag(val x: Float, val shownWidth: Dp, val setWidth: Dp)

internal val LocalParameterNameColumn = compositionLocalOf { ParameterNameColumn(ParamRowNameWidth, ParamRowNameWidthRange.start) }

/**
 * Sizes a name [indent] into [column]. Resolved while measuring, from the room the row has left, so resizing the
 * panel never recomposes the rows.
 */
internal fun Modifier.parameterNameWidth(column: ParameterNameColumn, indent: Dp = 0.dp): Modifier = layout { measurable, constraints ->
	val shown = if (constraints.hasBoundedWidth) column.widthIn(ParamRowNameStart + indent + constraints.maxWidth.toDp()) else column.width
	val width = (shown - indent).coerceAtLeast(8.dp).roundToPx()
	val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
	layout(width, placeable.height) { placeable.placeRelative(0, 0) }
}

/** Thin line between the names and the tracks; the list hovers and drags it for every row at once. */
@Composable
internal fun ParameterNameDivider(pad: Boolean = false) {
	val colors = LocalToolColors.current
	Box(
		modifier = Modifier
			.width(ParamRowDividerWidth)
			.fillMaxHeight(),
		contentAlignment = Alignment.Center,
	) {
		Box(
			Modifier
				.width(0.5.dp)
				.then(if (pad) Modifier.fillMaxHeight().padding(
					top = ParamPadInsetVertical,
					bottom = ParamPadInsetVertical + ParamRowDividerWidth,
				) else Modifier.fillMaxHeight(0.7f))
				.background(colors.divider),
		)
	}
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun EditableParameterName(
    param: Parameter,
    depth: Int,
    locked: Boolean,
    value: () -> Float,
    rowState: ParameterRowState,
    viewModel: PSD2LiveViewModel,
    related: Boolean,
    leadingExtraWidth: Dp = 0.dp,
    onSelectBoundObjects: () -> Unit = {},
) {
    // A click opens the definition, a right click the parameter's menu; the menu's dialog rows reuse the same
    // dialog with the state they need (properties, duplicate, delete confirmation).
    var dialogAction by remember(param.id) { mutableStateOf<ParameterDefinitionInitialAction?>(null) }
    var dialogFromMenu by remember(param.id) { mutableStateOf(false) }
    var menuOpen by remember(param.id) { mutableStateOf(false) }
    var menuAt by remember(param.id) { mutableStateOf(Offset.Zero) }
    val menuAnchor = remember { LayoutCoordsBox() }
    val nameCoordinates = remember { LayoutCoordsBox() }
    val restorePanelFocus = LocalParameterPanelFocus.current
    val editable = rowState.editable
    val menuEnabled = rowState.menuEnabled
    val physics = LocalParameterPhysicsStatus.current
    val physicsOutput = param.id.raw in physics.outputs
    val controlled = param.id.raw in physics.controlled
    val colors = LocalToolColors.current
    Box(Modifier.onGloballyPositioned { menuAnchor.value = it }) {
    TooltipArea(
        tooltip = { ParameterTooltip(param.name + if (physicsOutput) " · " +
            tr(if (controlled) "parameters.physicsControlled" else "parameters.physicsOutput") else "") },
        modifier = Modifier.parameterNameWidth(LocalParameterNameColumn.current, indent = (depth * ParamRowDepthIndent).dp + leadingExtraWidth),
        delayMillis = Motion.TooltipDelay,
    ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
    if (physicsOutput) {
        IconPhysics(active = controlled, modifier = Modifier.size(10.dp), tint = if (controlled) colors.textDisabled else colors.textMuted)
        Spacer(Modifier.width(2.dp))
    }
    ParameterName(
        param,
        locked = locked,
        modifier = Modifier
            .weight(1f)
            .onGloballyPositioned { nameCoordinates.value = it }
            .semantics {
                contentDescription = param.name + " — " + tr("parameters.properties") +
                    if (related) " — " + tr("parameters.related") else ""
            }
            .clickable(enabled = editable, onClickLabel = tr("parameters.properties")) {
                dialogFromMenu = false
                dialogAction = ParameterDefinitionInitialAction.PROPERTIES
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.button == PointerButton.Tertiary) {
                    onSelectBoundObjects()
                    event.changes.forEach { it.consume() }
                    return@onPointerEvent
                }
                if (event.button == PointerButton.Secondary && editable) {
                    // The menu opens at the press: translate it from the name into the layout that holds the popup.
                    val click = event.changes.firstOrNull()?.position ?: Offset.Zero
                    val anchor = menuAnchor.value
                    val name = nameCoordinates.value
                    menuAt = if (anchor != null && name != null && anchor.isAttached && name.isAttached)
                        anchor.localPositionOf(name, click) else click
                    menuOpen = true
                    event.changes.forEach { it.consume() }
                }
            },
    )
    }
    }
    PressMenu(expanded = menuOpen, press = menuAt, onDismissRequest = { menuOpen = false }) {
        ParameterNameMenu(param, locked, menuEnabled, related, viewModel, value, close = { menuOpen = false }) { action ->
            menuOpen = false
            dialogFromMenu = true
            dialogAction = action
        }
    }
    }
    val openDialog = dialogAction
    if (openDialog != null) {
        ParameterDefinitionDialog(param, rowState.current, viewModel, lockValue = value(), initialAction = openDialog) {
            dialogAction = null
            // A dialog opened from the menu gives the panel its focus back once it closes; the click path keeps its
            // existing focus behavior.
            if (dialogFromMenu) {
                dialogFromMenu = false
                restorePanelFocus()
            }
        }
    }
}

/**
 * The parameter name's right-click menu: the actions the definition dialog also holds, next to the ones the panel can
 * do itself. Rows act only while [enabled] (the document is editable and no edit is in flight); an ordinary row hands
 * focus back to the panel, a row that opens the dialog leaves focus to it.
 */
@Composable
internal fun ParameterNameMenu(
    param: Parameter,
    locked: Boolean,
    enabled: Boolean,
    /** Whether the selected mesh or deformer is keyed on [param]: only then can it be unbound. */
    related: Boolean,
    viewModel: PSD2LiveViewModel,
    currentValue: () -> Float,
    close: () -> Unit,
    openDialog: (ParameterDefinitionInitialAction) -> Unit,
) {
    val restorePanelFocus = LocalParameterPanelFocus.current
    fun act(action: () -> Unit) = invokeMenuAction(close, restorePanelFocus, action = action)
    fun showDialog(action: ParameterDefinitionInitialAction) =
        invokeMenuAction(close, restorePanelFocus, opensDialog = true) { openDialog(action) }

    val items = contextMenuItems {
        section(param.name.ifBlank { param.id.raw })
        action(tr("parameters.menu.properties"), enabled = enabled, onClick = { showDialog(ParameterDefinitionInitialAction.PROPERTIES) })
        action(tr("parameters.menu.reset"), enabled = enabled, icon = { IconReset(Modifier.size(12.dp), it) }, onClick = { act { viewModel.resetParameter(param.id) } })
        action(
            label = tr(if (locked) "parameters.menu.unlock" else "parameters.menu.lock"),
            enabled = enabled,
            selected = locked,
            icon = { IconLock(locked = locked, modifier = Modifier.size(12.dp), tint = it) },
            onClick = { act { viewModel.toggleParameterLock(param.id, currentValue()) } },
        )
        divider()
        action(tr("parameters.menu.duplicate"), enabled = enabled, onClick = { showDialog(ParameterDefinitionInitialAction.COPY) })
        action(tr("parameters.menu.copyId"), enabled = enabled, onClick = { act { DesktopUtils.copyToClipboard(param.id.raw) } })
        if (related) {
            action(
                label = tr("parameters.menu.unbind"),
                enabled = enabled,
                hint = tr("parameters.menu.unbindHint"),
                onClick = { act { viewModel.unbindParameterFromSelection(param.id) } },
            )
        }
        divider()
        action(tr("parameters.delete"), enabled = enabled, danger = true, icon = { IconTrash(Modifier.size(12.dp), it) }, onClick = { showDialog(ParameterDefinitionInitialAction.DELETE) })
    }

    CascadingContextMenu(items = items, width = 232.dp)
}
