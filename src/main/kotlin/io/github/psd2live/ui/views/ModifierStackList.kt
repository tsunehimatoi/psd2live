package io.github.psd2live.ui.views

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.ModifierUpgradeCandidate
import io.github.psd2live.core.modifier.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.ModifierConflict
import io.github.psd2live.ui.state.ModifierConflictAnalysis
import io.github.psd2live.ui.state.ModifierConflictSeverity
import io.github.psd2live.ui.state.ModifierOrderHierarchy
import io.github.psd2live.ui.state.ModifierOrderRowMeta
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.*
import kotlinx.serialization.json.*
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.rig.model.ParameterGroupId
import io.github.psd2live.rig.model.ParameterNode

private data class ModifierStackRowEntry(
    val node: ModifierPanelNode,
    val depth: Int,
    val instance: RigModifierInstance?,
    val orderNumber: Int,
    val name: String,
    val descendants: Set<String>,
    val layout: ParamItemLayout,
)

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ModifierStackList(stack: RigModifierStack, reports: Map<String, JsonObject>, vm: PSD2LiveViewModel,
    ordering: Boolean, enabled: Boolean, selectedId: String?,
    relations: ModifierStackRelations = ModifierStackRelations.Empty,
    orderHierarchy: Map<String, ModifierOrderRowMeta> = emptyMap(),
    upgradesById: Map<String, ModifierUpgradeCandidate> = emptyMap(),
    activeEditStage: String = "final",
    canSwitchStage: Boolean = enabled,
    scrollToId: String? = null,
    scrollNonce: Int = 0,
    onScrollHandled: () -> Unit = {},
    onRequestApply: (String) -> Unit = {},
    onInsertManualAfter: (Int) -> Unit = {},
    onExtractOverrides: (String) -> Unit = {},
    onLocateInOrder: (String) -> Unit = {},
    onInspectContract: (String) -> Unit = {},
    onSelect: (String) -> Unit) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val nodes = remember(stack) { RigModifierOrganization.nodes(stack) }
    val conflicts = remember(stack, reports) { ModifierConflictAnalysis.stackConflicts(stack, reports) }
    val activeRelations = remember(stack, reports, selectedId, relations) {
        if (relations != ModifierStackRelations.Empty || selectedId == null) relations
        else ModifierContractAnalysis.relations(stack, reports, selectedId)
    }
    val resolvedOrderHierarchy = remember(stack, orderHierarchy) {
        orderHierarchy.ifEmpty { ModifierOrderHierarchy.compute(stack) }
    }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    var renaming by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf<String?>(null) }
    var menuOffset by remember { mutableStateOf(Offset.Zero) }
    // Plain HashMap so scrolling does not dirty SnapshotState on every row pixel movement.
    val bounds = remember { HashMap<String, ParamItemLayout>() }
    val drag = remember { ParameterDragState() }
    val preview = rememberGraphicsLayer()
    val listState = rememberLazyListState()
    val container = remember { LayoutCoordsBox() }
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
        val parent = container.value ?: return
        if (!enabled || !parent.isAttached || !row.isAttached) return
        val top = parent.localPositionOf(row, Offset.Zero).y
        val measured = bounds[layout.key] ?: layout.copy(top = top, bottom = top + row.size.height)
        expected = vm.modifierEditState()
        drag.onPress(measured, parent.localPositionOf(row, position))
    }

    val instanceById = remember(stack) { stack.instances.associateBy { it.id } }
    val orderById = remember(stack) {
        HashMap<String, Int>(stack.instances.size).apply {
            stack.instances.forEachIndexed { idx, inst -> put(inst.id, idx + 1) }
        }
    }
    val cursorOrderNumber = remember(activeEditStage, orderById, stack.instances.size) {
        when {
            activeEditStage == "base" -> 0
            activeEditStage == "final" || activeEditStage == "auto" -> stack.instances.size + 1
            activeEditStage.startsWith("modifier:") -> orderById[activeEditStage.removePrefix("modifier:")] ?: (stack.instances.size + 1)
            activeEditStage.startsWith("after:") -> orderById[activeEditStage.removePrefix("after:")] ?: (stack.instances.size + 1)
            else -> stack.instances.size + 1
        }
    }
    val childrenByParent = remember(nodes) { nodes.groupBy { it.parent } }
    val descendantsByFolder = remember(nodes) {
        HashMap<String, Set<String>>().apply {
            for (node in nodes) {
                if (node.name != null) put(node.id, RigModifierOrganization.descendants(nodes, node.id))
            }
        }
    }
    val collapsedSnapshot = collapsed.toMap()
    val visible = remember(stack, nodes, ordering, collapsedSnapshot, instanceById, orderById, childrenByParent, descendantsByFolder) {
        val result = ArrayList<ModifierStackRowEntry>(nodes.size)
        fun appendEntry(node: ModifierPanelNode, depth: Int) {
            val instance = instanceById[node.id]
            if (node.name == null && instance == null) return
            val isFolder = node.name != null
            val name = if (isFolder) {
                folderName(node)
            } else {
                instance?.config?.get("name")?.jsonPrimitive?.contentOrNull ?: modifierName(requireNotNull(instance).type)
            }
            val descendants = if (isFolder) descendantsByFolder[node.id].orEmpty() else emptySet()
            val layout = ParamItemLayout(
                key = node.id,
                id = node.id,
                kind = if (isFolder) "folder" else "modifier",
                name = name,
                parentGroupId = node.parent,
                isFolder = isFolder,
                descendantGroupIds = descendants,
                top = 0f,
                bottom = 0f,
            )
            result += ModifierStackRowEntry(
                node = node,
                depth = depth,
                instance = instance,
                orderNumber = orderById[node.id] ?: 0,
                name = name,
                descendants = descendants,
                layout = layout,
            )
        }
        if (ordering) {
            for (inst in stack.instances) appendEntry(ModifierPanelNode(inst.id), 0)
        } else {
            val visited = HashSet<String>(nodes.size)
            fun visit(parent: String?, depth: Int) {
                for (node in childrenByParent[parent].orEmpty()) {
                    if (visited.add(node.id)) {
                        appendEntry(node, depth)
                        if (node.name != null && collapsedSnapshot[node.id] != true) visit(node.id, depth + 1)
                    }
                }
            }
            visit(null, 0)
        }
        result
    }

    LaunchedEffect(scrollToId, scrollNonce, visible.size, ordering) {
        val target = scrollToId ?: return@LaunchedEffect
        val idx = visible.indexOfFirst { it.node.id == target }
        if (idx >= 0) {
            listState.animateScrollToItem(if (ordering) idx + 1 else idx)
            onScrollHandled()
        } else if (!ordering && target in instanceById) {
            var parentId = nodes.firstOrNull { it.id == target }?.parent
            var expandedAny = false
            val seen = HashSet<String>()
            while (parentId != null && seen.add(parentId)) {
                if (collapsed[parentId] == true) {
                    collapsed[parentId] = false
                    expandedAny = true
                }
                parentId = nodes.firstOrNull { it.id == parentId }?.parent
            }
            if (!expandedAny) onScrollHandled()
        }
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
            ModifierRowTooltip(tr("modifier.reorder")) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 24.dp)
                        .background(colors.panelElevated)
                        .padding(horizontal = Spacing.Margin, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr("modifier.order.headerHint"),
                        style = typography.caption.copy(fontSize = 10.sp),
                        color = colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Divider(color = colors.divider, thickness = 1.dp)
        }
        if (stack.instances.isEmpty()) Text(
            text = tr("modifier.empty"),
            color = colors.textMuted,
            style = typography.caption,
            modifier = Modifier.padding(Spacing.Margin),
        )
        Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { container.value = it }
            .onPointerEvent(PointerEventType.Move) { event ->
                if (drag.isPressed) event.changes.firstOrNull()?.let { drag.onMove(it.position, bounds.values) }
            }
            .onPointerEvent(PointerEventType.Release) { event ->
                if (event.button == PointerButton.Primary && drag.isPressed) drag.onRelease { item, target ->
                    if (ordering) {
                        val remaining = stack.instances.filterNot { it.id == item.id }
                        val index = when (target) {
                            is ParamDropTarget.Before -> remaining.indexOfFirst { it.id == target.id }.takeIf { it >= 0 }
                            is ParamDropTarget.Append, ParamDropTarget.Root -> remaining.size
                            else -> null
                        }
                        if (enabled && index != null && index != stack.index(item.id)) {
                            val violation = ModifierContractAnalysis.validateMove(stack, item.id, index, reports)
                            if (violation != null) {
                                val movingLabel = instanceById[violation.movingId]?.let {
                                    it.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(it.type)
                                } ?: violation.movingId
                                val relatedLabel = instanceById[violation.relatedId]?.let {
                                    it.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(it.type)
                                } ?: violation.relatedId
                                val message = when (violation.kind) {
                                    ModifierMoveViolationKind.CONSUMER_BEFORE_PROVIDER ->
                                        tr("modifier.move.blocked.consumerBeforeProvider", movingLabel, relatedLabel, violation.detail)
                                    ModifierMoveViolationKind.PROVIDER_AFTER_CONSUMER ->
                                        tr("modifier.move.blocked.providerAfterConsumer", movingLabel, relatedLabel, violation.detail)
                                }
                                vm.reportModifierError(message)
                            } else {
                                vm.editModifier("modifier_move", buildJsonObject {
                                    put("id", item.id); put("index", index)
                                }, expected)
                            }
                        }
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
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(end = Spacing.Margin),
            ) {
                if (ordering) {
                    item(key = "__stage_anchor_base__", contentType = "stage_anchor") {
                        StageBoundaryAnchorRow(
                            label = tr("editor.deformation.stage.base.anchor"),
                            tooltip = tr("editor.deformation.stage.base.desc"),
                            isEnd = false,
                            active = activeEditStage == "base",
                            enabled = canSwitchStage || activeEditStage == "base",
                            onClick = { vm.changeGeometryEditStage(if (activeEditStage == "base") "final" else "base") },
                        )
                    }
                }
                items(
                    items = visible,
                    key = { it.node.id },
                    contentType = { if (it.node.name != null) "folder" else "modifier" },
                ) { entry ->
                    val node = entry.node
                    val depth = entry.depth
                    val instance = entry.instance
                    val name = entry.name
                    val descendants = entry.descendants
                    val layout = entry.layout
                    val rowCoords = remember { LayoutCoordsBox() }
                    DisposableEffect(node.id, ordering) { onDispose { bounds.remove(node.id) } }
                    Box(Modifier.fillMaxWidth().parameterDragRow(layout, drag, bounds.values, preview)
                        .onPointerEvent(PointerEventType.Press) { event ->
                            if (event.button == PointerButton.Primary && !drag.isPressed) drag.suppressClick = false
                        }
                        .onGloballyPositioned { row ->
                            rowCoords.value = row
                            val parent = container.value
                            if (parent != null && parent.isAttached && row.isAttached) {
                                val top = parent.localPositionOf(row, Offset.Zero).y
                                val bottom = top + row.size.height
                                val prev = bounds[node.id]
                                if (prev == null ||
                                    kotlin.math.abs(prev.top - top) > 0.05f ||
                                    kotlin.math.abs(prev.bottom - bottom) > 0.05f ||
                                    prev.name != layout.name ||
                                    prev.parentGroupId != layout.parentGroupId ||
                                    prev.descendantGroupIds != layout.descendantGroupIds
                                ) {
                                    bounds[node.id] = layout.copy(top = top, bottom = bottom)
                                }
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
                            val isUpstreamProvider = !isSelected && instance.id in activeRelations.upstreamProviders
                            val isDownstreamConsumer = !isSelected && !isUpstreamProvider && instance.id in activeRelations.downstreamConsumers
                            val report = reports[instance.id]
                            val status = report?.get("status")?.jsonPrimitive?.content ?: "loading"
                            val conflict = conflicts[instance.id] ?: ModifierConflict.NONE
                            val guideColor = colors.divider.copy(alpha = 0.45f)
                            val isLockedApplied = stack.isLockedApplied(instance.id)
                            val isAuthorStage = instance.type == ModifierAuthorEdits.TYPE
                            val isEditingStage = activeEditStage == "modifier:${instance.id}" || activeEditStage == "after:${instance.id}"
                            val isDownstream = entry.orderNumber > cursorOrderNumber
                            val overridesList = stack.overrides[instance.id].orEmpty()
                            val overrideCount = overridesList.size
                            val hasLegacyOverrides = !isAuthorStage && overrideCount > 0
                            val overrideIssues = report?.get("override_issues")?.jsonArray.orEmpty()
                            val hasOrphanedOverride = overrideIssues.any { it.jsonObject["kind"]?.jsonPrimitive?.contentOrNull == "orphaned" }
                            val hasConflictOverride = overrideIssues.any { it.jsonObject["kind"]?.jsonPrimitive?.contentOrNull == "conflict" }
                            val hasPendingWeights = stack.pendingWeightEdits[instance.id].orEmpty().isNotEmpty()
                            val upgrade = upgradesById[instance.id]
                            val orderMeta = if (ordering) resolvedOrderHierarchy[instance.id] else null
                            val isOrderHost = orderMeta?.role == ModifierRole.SCAFFOLD_AND_HOST
                            val isOrderIndentedAddon = orderMeta?.indentedUnderHost == true
                            val activeHostLabel = orderMeta?.activeUpstreamHostId?.let { hostId ->
                                instanceById[hostId]?.let { host ->
                                    host.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(host.type)
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 25.dp)
                                    .alpha(if (isDownstream) 0.5f else 1f)
                                    .background(when {
                                        isSelected -> colors.selection
                                        isEditingStage -> colors.accent.copy(alpha = 0.09f)
                                        isUpstreamProvider -> colors.accent.copy(alpha = 0.05f)
                                        hovered && !drag.isDragging -> colors.controlHover
                                        isOrderHost -> colors.panelElevated.copy(alpha = 0.45f)
                                        else -> Color.Transparent
                                    })
                                    .drawBehind {
                                        if (!ordering) {
                                            for (level in 1..depth) {
                                                val x = (4 + (level - 1) * 8 + 4).dp.toPx()
                                                drawLine(guideColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.dp.toPx())
                                            }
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
                                    .padding(start = (6 + depth * 8).dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (ordering) {
                                    Text(
                                        text = "${entry.orderNumber}",
                                        style = typography.caption.copy(fontSize = 9.5.sp),
                                        color = colors.textMuted,
                                        modifier = Modifier.widthIn(min = 16.dp),
                                    )
                                    if (isOrderIndentedAddon) {
                                        Spacer(Modifier.width(12.dp))
                                    }
                                }
                                CompactCheckbox(instance.enabled && status !in setOf("failed", "missing_dependency", "missing_plugin"), { value -> vm.editModifier("modifier_enable", buildJsonObject {
                                    put("id", instance.id); put("enabled", value)
                                }) }, enabled = enabled && !isLockedApplied)
                                if (isAuthorStage) {
                                    IconManualEdits(
                                        modifier = Modifier.size(11.dp),
                                        tint = if (isSelected) colors.accent else colors.textMuted,
                                    )
                                }
                                val rowColor = when {
                                    conflict.severity == ModifierConflictSeverity.HARD -> if (instance.enabled) colors.error else colors.error.copy(alpha = 0.7f)
                                    conflict.severity == ModifierConflictSeverity.SOFT -> if (instance.enabled) colors.warning else colors.warning.copy(alpha = 0.7f)
                                    instance.enabled -> colors.textPrimary
                                    else -> colors.textMuted
                                }
                                Text(
                                    text = name,
                                    style = typography.body.copy(
                                        fontSize = 11.sp,
                                        fontWeight = if (isOrderHost && instance.enabled) FontWeight.Medium else FontWeight.Normal,
                                    ),
                                    color = rowColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(start = 1.dp),
                                )
                                // Content & state micro-indicators (manual edits, solidified lock, non-override alerts, plugin upgrades)
                                if (isAuthorStage && overrideCount > 0) {
                                    val targetCount = remember(overridesList) {
                                        overridesList.mapNotNull { it["target"]?.jsonPrimitive?.contentOrNull ?: it["id"]?.jsonPrimitive?.contentOrNull }.distinct().size
                                    }
                                    val hasOverrideIssue = hasOrphanedOverride || hasConflictOverride
                                    val pillTone = when {
                                        hasOrphanedOverride -> colors.error
                                        hasConflictOverride -> colors.warning
                                        else -> colors.textMuted
                                    }
                                    val pillBg = when {
                                        hasOrphanedOverride -> colors.error.copy(alpha = 0.16f)
                                        hasConflictOverride -> colors.warning.copy(alpha = 0.16f)
                                        else -> colors.controlBackground.copy(alpha = 0.75f)
                                    }
                                    val pillTooltip = when {
                                        hasOrphanedOverride -> tr("modifier.overrides.orphanedTooltip", overrideCount)
                                        hasConflictOverride -> tr("modifier.overrides.conflictTooltip", overrideCount)
                                        else -> tr("modifier.authorEdits.summary", overrideCount, targetCount)
                                    }
                                    ModifierRowTooltip(pillTooltip, textColor = if (hasOverrideIssue) pillTone else colors.textPrimary) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(Corners.Control))
                                                .background(pillBg)
                                                .then(
                                                    if (hasOverrideIssue) {
                                                        Modifier.handCursor().clickable(
                                                            interactionSource = remember(instance.id) { MutableInteractionSource() },
                                                            indication = null,
                                                        ) { onInspectContract(instance.id) }
                                                    } else Modifier,
                                                )
                                                .padding(horizontal = 4.dp, vertical = 1.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = "$overrideCount",
                                                style = typography.caption.copy(fontSize = 9.sp),
                                                color = pillTone,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                } else if (hasLegacyOverrides) {
                                    val editTone = when {
                                        hasOrphanedOverride -> colors.error
                                        hasConflictOverride -> colors.warning
                                        else -> colors.accent.copy(alpha = 0.85f)
                                    }
                                    val editTooltip = when {
                                        hasOrphanedOverride -> tr("modifier.overrides.orphanedTooltip", overrideCount)
                                        hasConflictOverride -> tr("modifier.overrides.conflictTooltip", overrideCount)
                                        else -> tr("modifier.overrides.badgeTooltip", overrideCount)
                                    }
                                    ModifierRowTooltip(editTooltip, textColor = if (hasOrphanedOverride || hasConflictOverride) editTone else colors.textPrimary) {
                                        Box(
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(RoundedCornerShape(Corners.Control))
                                                .background(editTone.copy(alpha = if (hasOrphanedOverride || hasConflictOverride) 0.16f else 0.11f))
                                                .then(
                                                    if (hasOrphanedOverride || hasConflictOverride) {
                                                        Modifier.handCursor().clickable(
                                                            interactionSource = remember(instance.id) { MutableInteractionSource() },
                                                            indication = null,
                                                        ) { onInspectContract(instance.id) }
                                                    } else Modifier,
                                                ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            IconManualEdits(modifier = Modifier.size(10.dp), tint = editTone)
                                        }
                                    }
                                }
                                if (hasPendingWeights) {
                                    ModifierRowTooltip(tr("modifier.pendingWeight.tooltip"), textColor = colors.warning) {
                                        Box(
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(RoundedCornerShape(Corners.Control))
                                                .background(colors.warning.copy(alpha = 0.14f)),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            IconManualEdits(modifier = Modifier.size(10.dp), tint = colors.warning)
                                        }
                                    }
                                }
                                if (isLockedApplied) {
                                    ModifierRowTooltip(tr("modifier.applied.lockTooltip")) {
                                        Box(
                                            modifier = Modifier.size(16.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            IconLock(locked = true, modifier = Modifier.size(10.dp), tint = colors.textMuted)
                                        }
                                    }
                                }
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
                                    ModifierRowTooltip(badgeText, textColor = badgeColor) {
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
                                if (upgrade != null) {
                                    val chipInteraction = remember(instance.id) { MutableInteractionSource() }
                                    val chipHovered by chipInteraction.collectIsHoveredAsState()
                                    val chipLabel = if (upgrade.currentRef.version != upgrade.latestRef.version) {
                                        "${upgrade.currentRef.version}→${upgrade.latestRef.version}"
                                    } else {
                                        tr("modifier.upgrade.action")
                                    }
                                    ModifierRowTooltip(tr("modifier.upgrade.tooltip", upgrade.currentRef.version, upgrade.latestRef.version)) {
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
                                                .hoverable(chipInteraction)
                                                .then(if (enabled) Modifier.handCursor() else Modifier)
                                                .clickable(
                                                    enabled = enabled,
                                                    interactionSource = chipInteraction,
                                                    indication = null,
                                                ) { vm.upgradeModifier(instance.id) }
                                                .padding(horizontal = 4.dp, vertical = 1.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = chipLabel,
                                                style = typography.caption.copy(fontSize = 9.sp),
                                                color = if (enabled) colors.accent else colors.textMuted,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                                if (ordering && orderMeta != null) {
                                    ModifierOrderRoleCue(role = orderMeta.role, activeHostLabel = activeHostLabel)
                                }
                                // Fixed 4-column zero-jitter trailing rail: [Relation 16dp] [StageCursor 18dp] [Remove 18dp] [Drag 14dp]
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    // Column 1: Upstream / Downstream flow direction (16dp fixed)
                                    if (isUpstreamProvider || isDownstreamConsumer) {
                                        val relationTooltip = tr(if (isUpstreamProvider) "modifier.relation.upstream.tooltip" else "modifier.relation.downstream.tooltip")
                                        ModifierRowTooltip(relationTooltip) {
                                            Box(
                                                modifier = Modifier
                                                    .size(16.dp)
                                                    .clip(RoundedCornerShape(Corners.Control))
                                                    .background(if (isUpstreamProvider) colors.accent.copy(alpha = 0.14f) else Color.Transparent),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                IconFlowDirection(
                                                    upstream = isUpstreamProvider,
                                                    modifier = Modifier.size(10.dp),
                                                    tint = if (isUpstreamProvider) colors.accent else colors.textMuted,
                                                )
                                            }
                                        }
                                    } else {
                                        Spacer(Modifier.width(16.dp))
                                    }
                                    // Column 2: Edit stage cursor (18dp fixed)
                                    if (status == "active" && (isEditingStage || hovered || isSelected)) {
                                        val stageTarget = if (isAuthorStage) "modifier:${instance.id}" else "after:${instance.id}"
                                        ModifierRowGhostIconButton(
                                            onClick = {
                                                vm.changeGeometryEditStage(if (isEditingStage) "final" else stageTarget)
                                            },
                                            enabled = canSwitchStage || isEditingStage,
                                            active = isEditingStage,
                                            tooltip = tr(if (isEditingStage) "modifier.stage.returnFinal" else "modifier.stage.editHere"),
                                        ) { tint ->
                                            IconStageCursor(
                                                active = isEditingStage,
                                                modifier = Modifier.size(11.dp),
                                                tint = tint,
                                            )
                                        }
                                    } else {
                                        Spacer(Modifier.width(18.dp))
                                    }
                                    // Column 3: Remove action (18dp fixed, hover-only, borderless)
                                    if (hovered && enabled && !isLockedApplied) {
                                        ModifierRowGhostIconButton(
                                            onClick = { vm.editModifier("modifier_remove", buildJsonObject { put("id", instance.id) }) },
                                            enabled = enabled,
                                            danger = true,
                                            tooltip = tr("modifier.remove"),
                                        ) { tint ->
                                            IconClose(modifier = Modifier.size(9.dp), tint = tint)
                                        }
                                    } else {
                                        Spacer(Modifier.width(18.dp))
                                    }
                                    // Column 4: Drag handle (14dp fixed, flush right, aligned with folder rows)
                                    if (!isLockedApplied) {
                                        val handleAlpha = when {
                                            hovered || isSelected -> 0.9f
                                            ordering -> 0.45f
                                            else -> 0.28f
                                        }
                                        ParameterDragHandle(
                                            onDragPress = { position, row -> startDrag(layout, position, row) },
                                            rowCoords = rowCoords,
                                            tint = colors.textMuted.copy(alpha = handleAlpha),
                                        )
                                    } else {
                                        Spacer(Modifier.width(14.dp))
                                    }
                                }
                            }
                            if (menu == instance.id) {
                                val isApplied = instance.id in stack.appliedNodes
                                val isLocked = stack.isLockedApplied(instance.id)
                                val stageTarget = if (isAuthorStage) "modifier:${instance.id}" else "after:${instance.id}"
                                val canRestore = status == "missing_plugin" && upgrade != null
                                val canUpgrade = upgrade != null && !canRestore
                                PressMenu(expanded = true, press = menuOffset, onDismissRequest = { menu = null }) {
                                    MenuGlide(Modifier.width(IntrinsicSize.Max).widthIn(min = 196.dp)) {
                                        Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 196.dp)) {
                                            FloatingMenuSection(tr("modifier.menu.section.stage"))
                                            FloatingMenuRow(
                                                label = tr(if (isEditingStage) "modifier.stage.returnFinal" else "modifier.menu.editHere"),
                                                onClick = {
                                                    menu = null
                                                    vm.changeGeometryEditStage(if (isEditingStage) "final" else stageTarget)
                                                },
                                                selected = isEditingStage,
                                                bar = false,
                                                enabled = (canSwitchStage || isEditingStage) && status == "active",
                                                icon = { tint -> IconStageCursor(active = isEditingStage, modifier = Modifier.size(12.dp), tint = if (isEditingStage) colors.accent else tint) },
                                            )
                                            FloatingMenuRow(
                                                label = tr("modifier.authorEdits.insertBelow"),
                                                onClick = { menu = null; onInsertManualAfter(entry.orderNumber) },
                                                enabled = enabled,
                                                icon = { tint -> IconManualEdits(modifier = Modifier.size(12.dp), tint = tint) },
                                            )
                                            if (hasLegacyOverrides) {
                                                FloatingMenuRow(
                                                    label = tr("modifier.overrides.extract"),
                                                    onClick = { menu = null; onExtractOverrides(instance.id) },
                                                    enabled = enabled,
                                                    warning = hasOrphanedOverride || hasConflictOverride,
                                                    trailing = tr("modifier.overrides.countShort", overrideCount),
                                                    icon = { tint -> IconManualEdits(modifier = Modifier.size(12.dp), tint = tint) },
                                                )
                                            }
                                            if (!ordering) {
                                                FloatingMenuRow(
                                                    label = tr("modifier.menu.locateInOrder"),
                                                    onClick = { menu = null; onLocateInOrder(instance.id) },
                                                    enabled = enabled,
                                                    trailing = "#${entry.orderNumber}",
                                                    icon = { tint -> IconFlowDirection(upstream = false, modifier = Modifier.size(11.dp), tint = tint) },
                                                )
                                            }
                                            FloatingMenuDivider()
                                            if (canRestore) {
                                                FloatingMenuRow(
                                                    label = tr("modifier.recovery.restoreCurrent"),
                                                    onClick = { menu = null; vm.upgradeModifier(instance.id) },
                                                    enabled = enabled,
                                                    warning = true,
                                                    icon = { tint -> IconReset(modifier = Modifier.size(11.dp), tint = tint) },
                                                )
                                            }
                                            if (canUpgrade) {
                                                FloatingMenuRow(
                                                    label = tr("modifier.upgrade.action"),
                                                    onClick = { menu = null; vm.upgradeModifier(instance.id) },
                                                    enabled = enabled,
                                                    trailing = "v${upgrade.latestRef.version}",
                                                    icon = { tint -> IconReset(modifier = Modifier.size(11.dp), tint = tint) },
                                                )
                                            }
                                            FloatingMenuRow(
                                                label = tr(if (isApplied) "modifier.apply.mergeToBase" else "modifier.apply.menu"),
                                                onClick = { menu = null; onRequestApply(instance.id) },
                                                enabled = enabled && (isApplied || instance.enabled),
                                                icon = { tint -> IconCheck(modifier = Modifier.size(11.dp), tint = tint) },
                                            )
                                            FloatingMenuRow(
                                                label = tr("modifier.menu.inspectFlow"),
                                                onClick = { menu = null; onInspectContract(instance.id) },
                                                enabled = true,
                                                icon = { tint -> IconInfo(modifier = Modifier.size(11.dp), tint = tint) },
                                            )
                                            if (!isLocked) {
                                                FloatingMenuDivider()
                                                FloatingMenuRow(
                                                    label = tr(if (instance.enabled) "modifier.disable" else "modifier.enable"),
                                                    onClick = {
                                                        menu = null
                                                        vm.editModifier("modifier_enable", buildJsonObject {
                                                            put("id", instance.id); put("enabled", !instance.enabled)
                                                        })
                                                    },
                                                    enabled = enabled,
                                                    icon = { tint -> IconEye(visible = !instance.enabled, modifier = Modifier.size(12.dp), tint = tint) },
                                                )
                                                FloatingMenuRow(
                                                    label = tr("modifier.remove"),
                                                    onClick = {
                                                        menu = null
                                                        vm.editModifier("modifier_remove", buildJsonObject { put("id", instance.id) })
                                                    },
                                                    enabled = enabled,
                                                    danger = true,
                                                    icon = { tint -> IconTrash(modifier = Modifier.size(12.dp), tint = tint) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (ordering) {
                    item(key = "__stage_anchor_final__", contentType = "stage_anchor") {
                        StageBoundaryAnchorRow(
                            label = tr("editor.deformation.stage.final.anchor"),
                            tooltip = tr("editor.deformation.stage.final.desc"),
                            isEnd = true,
                            active = activeEditStage == "final" || activeEditStage == "auto",
                            enabled = enabled,
                            onClick = { vm.changeGeometryEditStage("final") },
                        )
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(listState), Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp))
            ParameterDragPreview(drag, preview)
        }
    }
}

private data class OrderRoleCueVisual(
    val label: String,
    val tooltip: String,
    val textColor: Color,
    val bgColor: Color,
)

@Composable
private fun ModifierOrderRoleCue(
    role: ModifierRole,
    activeHostLabel: String?,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val visual = when (role) {
        ModifierRole.SCAFFOLD_AND_HOST -> OrderRoleCueVisual(
            label = tr("modifier.order.role.host"),
            tooltip = tr("modifier.order.role.host.tooltip"),
            textColor = colors.accent,
            bgColor = colors.accent.copy(alpha = 0.12f),
        )
        ModifierRole.HOST_ADDON -> OrderRoleCueVisual(
            label = tr("modifier.order.role.addon"),
            tooltip = if (activeHostLabel != null) tr("modifier.order.role.addon.tooltipHost", activeHostLabel)
            else tr("modifier.order.role.addon.tooltip"),
            textColor = colors.textPrimary.copy(alpha = 0.85f),
            bgColor = colors.controlBackground,
        )
        ModifierRole.EFFECT_MODIFIER -> OrderRoleCueVisual(
            label = tr("modifier.order.role.effect"),
            tooltip = tr("modifier.order.role.effect.tooltip"),
            textColor = colors.textMuted,
            bgColor = colors.panelElevated,
        )
    }
    ModifierRowTooltip(visual.tooltip) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(Corners.Control))
                .background(visual.bgColor)
                .padding(horizontal = 4.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = visual.label,
                style = typography.caption.copy(fontSize = 9.sp),
                color = visual.textColor,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModifierRowTooltip(
    text: String,
    textColor: Color = LocalToolColors.current.textPrimary,
    content: @Composable () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    TooltipArea(
        tooltip = {
            Surface(
                color = colors.panelElevated,
                shape = RoundedCornerShape(Corners.Control),
                border = BorderStroke(1.dp, colors.border),
                elevation = 4.dp,
            ) {
                Text(
                    text = text,
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = textColor,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp).widthIn(max = 260.dp),
                )
            }
        },
        delayMillis = Motion.TooltipDelay,
        content = content,
    )
}

@Composable
private fun ModifierRowGhostIconButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    active: Boolean = false,
    danger: Boolean = false,
    tooltip: String? = null,
    size: Dp = 18.dp,
    content: @Composable (Color) -> Unit,
) {
    val colors = LocalToolColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgColor = when {
        active -> colors.accent.copy(alpha = if (hovered && enabled) 0.24f else 0.16f)
        hovered && enabled && danger -> colors.error.copy(alpha = 0.14f)
        hovered && enabled -> colors.controlHover
        else -> Color.Transparent
    }
    val tint = when {
        !enabled -> colors.textDisabled
        active -> colors.accent
        hovered && danger -> colors.error
        hovered -> colors.textPrimary
        else -> colors.textMuted
    }
    val button = @Composable {
        Box(
            modifier = Modifier
                .size(size)
                .clip(RoundedCornerShape(Corners.Control))
                .background(bgColor)
                .hoverable(interaction)
                .handCursor(enabled)
                .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            content(tint)
        }
    }
    if (!tooltip.isNullOrBlank()) {
        ModifierRowTooltip(tooltip) { button() }
    } else {
        button()
    }
}

@Composable
private fun StageBoundaryAnchorRow(
    label: String,
    tooltip: String,
    isEnd: Boolean,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    ModifierRowTooltip(tooltip) {
        Column(Modifier.fillMaxWidth()) {
            if (isEnd) Divider(color = colors.divider.copy(alpha = 0.55f), thickness = 1.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 24.dp)
                    .background(
                        when {
                            active -> colors.accent.copy(alpha = 0.09f)
                            hovered && enabled -> colors.controlHover
                            else -> colors.panelElevated.copy(alpha = 0.4f)
                        },
                    )
                    .hoverable(interaction)
                    .handCursor(enabled)
                    .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
                    .padding(start = 6.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(
                    modifier = Modifier.width(16.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    IconPipelineTerminal(
                        isEnd = isEnd,
                        modifier = Modifier.size(11.dp),
                        tint = if (active) colors.accent else colors.textMuted,
                    )
                }
                Text(
                    text = label,
                    style = typography.caption.copy(
                        fontSize = 10.5.sp,
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (active) colors.accent else colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // Align IconStageCursor strictly with modifier rows' Column 2 in the 4-column trailing rail
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Spacer(Modifier.width(16.dp))
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(RoundedCornerShape(Corners.Control))
                            .background(if (active) colors.accent.copy(alpha = 0.16f) else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (active || (hovered && enabled)) {
                            IconStageCursor(
                                active = active,
                                modifier = Modifier.size(11.dp),
                                tint = if (active) colors.accent else colors.textMuted,
                            )
                        }
                    }
                    Spacer(Modifier.width(18.dp))
                    Spacer(Modifier.width(14.dp))
                }
            }
            if (!isEnd) Divider(color = colors.divider.copy(alpha = 0.55f), thickness = 1.dp)
        }
    }
}
