package io.github.psd2live.ui.views

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.ModifierUpgradeCandidate
import io.github.psd2live.core.modifier.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.ModifierConflict
import io.github.psd2live.ui.state.ModifierConflictAnalysis
import io.github.psd2live.ui.state.ModifierConflictSeverity
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.*
import kotlinx.serialization.json.*
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterNode

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ModifierStackList(stack: RigModifierStack, reports: Map<String, JsonObject>, vm: PSD2LiveViewModel,
    ordering: Boolean, enabled: Boolean, selectedId: String?,
    upgradesById: Map<String, ModifierUpgradeCandidate> = emptyMap(),
    onRequestApply: (String) -> Unit = {},
    onSelect: (String) -> Unit) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val nodes = remember(stack) { RigModifierOrganization.nodes(stack) }
    val conflicts = remember(stack, reports) { ModifierConflictAnalysis.stackConflicts(stack, reports) }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    var renaming by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf<String?>(null) }
    var menuOffset by remember { mutableStateOf(Offset.Zero) }
    val bounds = remember { mutableStateMapOf<String, ParamItemLayout>() }
    val drag = remember { ParameterDragState() }
    val preview = rememberGraphicsLayer()
    val scroll = rememberScrollState()
    var container by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var expected by remember { mutableStateOf<String?>(null) }
    val folderIds = remember(nodes) { nodes.filter { it.name != null }.map { it.id } }

    LaunchedEffect(stack, enabled, ordering) { drag.clear() }
    fun organize(next: List<ModifierPanelNode>, state: String? = vm.modifierEditState()) {
        if (enabled && next != nodes) vm.editModifier("modifier_organize", buildJsonObject { put("nodes", RigModifierOrganization.encode(next)) }, state)
    }
    fun folderName(node: ModifierPanelNode): String = requireNotNull(node.name).let { if (it.startsWith("@")) tr(it.drop(1)) else it }
    fun newFolder(parent: String?) {
        var index = 1
        while (nodes.any { it.id == "folder/user-$index" }) index++
        val id = "folder/user-$index"
        organize(nodes + ModifierPanelNode(id, parent, tr("parameters.newFolderName")))
        collapsed[parent.orEmpty()] = false
        renaming = id; renameDraft = tr("parameters.newFolderName")
    }
    fun startDrag(layout: ParamItemLayout, position: Offset, row: LayoutCoordinates) {
        val parent = container ?: return
        if (!enabled || !parent.isAttached || !row.isAttached) return
        val measured = bounds[layout.key] ?: return
        expected = vm.modifierEditState()
        drag.onPress(measured, parent.localPositionOf(row, position))
    }
    val visible = mutableListOf<Pair<ModifierPanelNode, Int>>()
    if (ordering) stack.instances.forEach { visible += ModifierPanelNode(it.id) to 0 }
    else {
        val visited = hashSetOf<String>()
        fun visit(parent: String?, depth: Int) {
            nodes.filter { it.parent == parent }.forEach { node ->
                if (visited.add(node.id)) {
                    visible += node to depth
                    if (node.name != null && collapsed[node.id] != true) visit(node.id, depth + 1)
                }
            }
        }
        visit(null, 0)
    }
    Column(Modifier.fillMaxSize()) {
        if (!ordering) {
            PanelToolbar(labels = listOf(tr("parameters.newFolderShort")), iconCount = 3) { labels ->
                PanelToolButton(tr("parameters.newFolderShort"), labels > 0, { newFolder(null) }, enabled, tr("parameters.newFolder")) { IconFolder() }
                Spacer(Modifier.weight(1f))
                PanelExpandCollapseButtons(
                    onExpandAll = { folderIds.forEach { collapsed[it] = false } },
                    onCollapseAll = { folderIds.forEach { collapsed[it] = true } },
                    enabled = folderIds.isNotEmpty(),
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .background(colors.panelElevated)
                    .padding(horizontal = Spacing.Margin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("modifier.reorder"),
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Divider(color = colors.divider, thickness = 1.dp)
        }
        if (stack.instances.isEmpty()) Text(
            text = tr("modifier.empty"),
            color = colors.textMuted,
            style = typography.caption,
            modifier = Modifier.padding(Spacing.Margin),
        )
        Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { container = it }
            .onPointerEvent(PointerEventType.Move) { event -> event.changes.firstOrNull()?.let { drag.onMove(it.position, bounds.values) } }
            .onPointerEvent(PointerEventType.Release) { event ->
                if (event.button == PointerButton.Primary && drag.isPressed) drag.onRelease { item, target ->
                    if (ordering) {
                        val remaining = stack.instances.filterNot { it.id == item.id }
                        val index = when (target) {
                            is ParamDropTarget.Before -> remaining.indexOfFirst { it.id == target.id }.takeIf { it >= 0 }
                            is ParamDropTarget.Append, ParamDropTarget.Root -> remaining.size
                            else -> null
                        }
                        if (enabled && index != null && index != stack.index(item.id)) vm.editModifier("modifier_move", buildJsonObject {
                            put("id", item.id); put("index", index)
                        }, expected)
                    } else {
                        val parent = when (target) {
                            is ParamDropTarget.Nest -> target.folderId
                            is ParamDropTarget.Before -> target.parentGroupId
                            is ParamDropTarget.Append -> target.parentGroupId
                            ParamDropTarget.Root -> null
                        }
                        organize(RigModifierOrganization.move(nodes, item.id, parent, (target as? ParamDropTarget.Before)?.id), expected)
                    }
                }
            }) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = Spacing.Margin)) {
                for ((node, depth) in visible) key(node.id) {
                    val instance = stack.instances.firstOrNull { it.id == node.id }
                    val name = if (node.name != null) folderName(node) else instance?.config?.get("name")?.jsonPrimitive?.contentOrNull ?: modifierName(requireNotNull(instance).type)
                    val descendants = if (node.name == null) emptySet() else RigModifierOrganization.descendants(nodes, node.id)
                    val layout = ParamItemLayout(node.id, node.id, if (node.name != null) "folder" else "modifier", name, node.parent, node.name != null, descendants, 0f, 0f)
                    var rowCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                    DisposableEffect(node.id, ordering) { onDispose { bounds.remove(node.id) } }
                    Box(Modifier.fillMaxWidth().parameterDragRow(layout, drag, bounds.values, preview)
                        .onPointerEvent(PointerEventType.Press) { event ->
                            if (event.button == PointerButton.Primary && !drag.isPressed) drag.suppressClick = false
                        }
                        .onGloballyPositioned { row ->
                            rowCoords = row
                            val parent = container
                            if (parent != null && parent.isAttached && row.isAttached) {
                                val top = parent.localPositionOf(row, Offset.Zero).y
                                bounds[node.id] = layout.copy(top = top, bottom = top + row.size.height)
                            }
                        }) {
                        if (node.name != null) ParameterFolderRow(
                            ParameterPanelRow.Folder(ParameterNode.Group(ParameterGroupId(node.id), name, true, emptyList()), depth,
                                collapsed[node.id] != true, node.parent, descendants),
                            renaming = renaming == node.id, renameDraft = renameDraft, onRenameDraft = { renameDraft = it },
                            onStartRename = { if (enabled) { renaming = node.id; renameDraft = name } },
                            onCommitRename = {
                                if (renaming == node.id) { val value = renameDraft.trim(); renaming = null
                                    if (value.isNotEmpty()) organize(nodes.map { if (it.id == node.id) it.copy(name = value) else it }) }
                            }, onCancelRename = { renaming = null },
                            onToggle = { if (drag.suppressClick) drag.suppressClick = false else collapsed[node.id] = collapsed[node.id] != true },
                            onDelete = { organize(nodes.filterNot { it.id == node.id }.map { if (it.parent == node.id) it.copy(parent = node.parent) else it }) },
                            onNewChildParameter = {}, onNewChildFolder = { newFolder(node.id) }, onLabelColor = {}, canCreateParameter = false,
                            menuOpen = menu == node.id, menuOffset = menuOffset,
                            onMenuOpenChange = { open, offset -> menu = if (open && enabled) node.id else null; offset?.let { menuOffset = it } },
                            onDragPress = { position, row -> startDrag(layout, position, row) }, showParameterTools = false)
                        else if (instance != null) {
                            val interaction = remember { MutableInteractionSource() }
                            val hovered by interaction.collectIsHoveredAsState()
                            val isSelected = selectedId == instance.id
                            val status = reports[instance.id]?.get("status")?.jsonPrimitive?.content ?: "loading"
                            val conflict = conflicts[instance.id] ?: ModifierConflict.NONE
                            val guideColor = colors.divider.copy(alpha = 0.45f)
                            val accentColor = colors.accent
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(25.dp)
                                    .background(when {
                                        isSelected -> colors.selection
                                        hovered && !drag.isDragging -> colors.controlHover
                                        else -> Color.Transparent
                                    })
                                    .drawBehind {
                                        if (isSelected) {
                                            drawRect(accentColor, topLeft = Offset.Zero, size = androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height))
                                        }
                                        for (level in 1..depth) {
                                            val x = (4 + (level - 1) * 8 + 4).dp.toPx()
                                            drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                                        }
                                    }
                                    .hoverable(interaction)
                                    .onPointerEvent(PointerEventType.Press) { event ->
                                        if (event.button == PointerButton.Secondary && enabled) {
                                            onSelect(instance.id)
                                            menuOffset = event.changes.firstOrNull()?.position ?: Offset.Zero
                                            menu = instance.id
                                            event.changes.firstOrNull()?.consume()
                                        }
                                    }
                                    .handCursor()
                                    .clickable(interactionSource = interaction, indication = null) {
                                        if (drag.suppressClick) drag.suppressClick = false else onSelect(instance.id)
                                    }
                                    .padding(start = (6 + depth * 8).dp, end = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                if (ordering) {
                                    Text(
                                        text = "${stack.index(instance.id) + 1}",
                                        style = typography.caption.copy(fontSize = 9.5.sp),
                                        color = colors.textMuted,
                                        modifier = Modifier.widthIn(min = 14.dp),
                                    )
                                }
                                CompactCheckbox(instance.enabled && status !in setOf("failed", "missing_dependency", "missing_plugin"), { value -> vm.editModifier("modifier_enable", buildJsonObject {
                                    put("id", instance.id); put("enabled", value)
                                }) }, enabled = enabled && instance.id !in stack.appliedNodes)
                                val rowColor = when {
                                    conflict.severity == ModifierConflictSeverity.HARD -> if (instance.enabled) colors.error else colors.error.copy(alpha = 0.7f)
                                    conflict.severity == ModifierConflictSeverity.SOFT -> if (instance.enabled) colors.warning else colors.warning.copy(alpha = 0.7f)
                                    instance.enabled -> colors.textPrimary
                                    else -> colors.textMuted
                                }
                                Text(
                                    text = if (instance.id in stack.appliedNodes) tr("modifier.applied.name", name) else name,
                                    style = typography.body.copy(fontSize = 11.sp),
                                    color = rowColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                val badgeColor = when {
                                    status == "failed" -> colors.error
                                    conflict.severity == ModifierConflictSeverity.HARD -> colors.error
                                    conflict.severity == ModifierConflictSeverity.SOFT -> colors.warning
                                    status != "active" -> colors.textMuted
                                    else -> null
                                }
                                val badgeText = when {
                                    conflict.severity != ModifierConflictSeverity.NONE -> conflict.messageKey?.let { tr(it) } ?: tr("modifier.status.$status")
                                    status != "active" -> tr("modifier.status.$status")
                                    else -> null
                                }
                                if (badgeColor != null && badgeText != null) {
                                    TooltipArea(
                                        tooltip = {
                                            Surface(
                                                color = colors.panelElevated,
                                                shape = RoundedCornerShape(Corners.Control),
                                                border = BorderStroke(1.dp, colors.border),
                                                elevation = 4.dp,
                                            ) {
                                                Text(
                                                    text = badgeText,
                                                    style = typography.caption.copy(fontSize = 10.sp),
                                                    color = badgeColor,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                                )
                                            }
                                        },
                                        delayMillis = Motion.TooltipDelay,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(Corners.Control))
                                                .background(badgeColor.copy(alpha = 0.16f))
                                                .padding(horizontal = 4.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "!",
                                                style = typography.caption.copy(fontSize = 9.5.sp),
                                                color = badgeColor,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                                val upgrade = upgradesById[instance.id]
                                if (upgrade != null) {
                                    val chipInteraction = remember(instance.id) { MutableInteractionSource() }
                                    val chipHovered by chipInteraction.collectIsHoveredAsState()
                                    val chipLabel = if (upgrade.currentRef.version != upgrade.latestRef.version) {
                                        "${upgrade.currentRef.version} → ${upgrade.latestRef.version}"
                                    } else {
                                        tr("modifier.upgrade.action")
                                    }
                                    TooltipArea(
                                        tooltip = {
                                            Surface(
                                                color = colors.panelElevated,
                                                shape = RoundedCornerShape(Corners.Control),
                                                border = BorderStroke(1.dp, colors.border),
                                                elevation = 4.dp,
                                            ) {
                                                Text(
                                                    text = tr("modifier.upgrade.tooltip", upgrade.currentRef.version, upgrade.latestRef.version),
                                                    style = typography.caption.copy(fontSize = 10.sp),
                                                    color = colors.textPrimary,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                                )
                                            }
                                        },
                                        delayMillis = Motion.TooltipDelay,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(Corners.Control))
                                                .background(
                                                    when {
                                                        !enabled -> colors.controlBackground.copy(alpha = 0.5f)
                                                        chipHovered -> colors.accent.copy(alpha = 0.28f)
                                                        else -> colors.accent.copy(alpha = 0.16f)
                                                    },
                                                )
                                                .border(
                                                    width = 1.dp,
                                                    color = if (enabled) colors.accent.copy(alpha = 0.45f) else colors.border,
                                                    shape = RoundedCornerShape(Corners.Control),
                                                )
                                                .hoverable(chipInteraction)
                                                .then(if (enabled) Modifier.handCursor() else Modifier)
                                                .clickable(
                                                    enabled = enabled,
                                                    interactionSource = chipInteraction,
                                                    indication = null,
                                                ) { vm.upgradeModifier(instance.id) }
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = chipLabel,
                                                style = typography.caption.copy(fontSize = 9.5.sp),
                                                color = if (enabled) colors.accent else colors.textMuted,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                                if (instance.id !in stack.appliedNodes) ParameterDragHandle({ position, row -> startDrag(layout, position, row) }, rowCoords)
                                CompactIconButton({ vm.editModifier("modifier_remove", buildJsonObject { put("id", instance.id) }) },
                                    enabled = enabled && instance.id !in stack.appliedNodes, tooltip = tr("modifier.remove"), size = 20.dp) { IconClose() }
                            }
                            if (menu == instance.id) {
                                val isApplied = instance.id in stack.appliedNodes
                                PressMenu(expanded = true, press = menuOffset, onDismissRequest = { menu = null }) {
                                    GlidingColumn(Modifier.width(IntrinsicSize.Max), if (isApplied) 1 else 3, highlights = { true }) { rowIndex ->
                                        when (rowIndex) {
                                            0 -> FloatingMenuRow(
                                                label = tr(if (isApplied) "modifier.apply.mergeToBase" else "modifier.apply.menu"),
                                                onClick = { menu = null; onRequestApply(instance.id) },
                                                enabled = enabled && (isApplied || instance.enabled),
                                            )
                                            1 -> FloatingMenuRow(
                                                label = tr(if (instance.enabled) "modifier.disable" else "modifier.enable"),
                                                onClick = {
                                                    menu = null
                                                    vm.editModifier("modifier_enable", buildJsonObject {
                                                        put("id", instance.id); put("enabled", !instance.enabled)
                                                    })
                                                },
                                                enabled = enabled,
                                            )
                                            else -> {
                                                FloatingMenuDivider()
                                                FloatingMenuRow(
                                                    label = tr("modifier.remove"),
                                                    onClick = {
                                                        menu = null
                                                        vm.editModifier("modifier_remove", buildJsonObject { put("id", instance.id) })
                                                    },
                                                    enabled = enabled,
                                                    danger = true,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp))
            ParameterDragPreview(drag, preview)
        }
    }
}
