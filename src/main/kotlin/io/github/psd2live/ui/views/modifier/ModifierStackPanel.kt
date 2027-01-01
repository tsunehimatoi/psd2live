/** Renders the modifier stack panel, inspection tabs, apply dialog, and modifier addition menu. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.window.Dialog
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuRadio
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.WorkspaceDocumentOperation
import io.github.psd2live.application.WorkspaceModifierPlan
import io.github.psd2live.application.WorkspaceModifierUpgrade
import io.github.psd2live.document.settings.RigTuning
import io.github.psd2live.core.modifier.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.ModifierConflict
import io.github.psd2live.ui.state.ModifierConflictAnalysis
import io.github.psd2live.ui.state.ModifierConflictSeverity
import io.github.psd2live.ui.state.ModifierOrderHierarchy
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.availability
import io.github.psd2live.ui.theme.*
import kotlinx.serialization.json.*

internal fun modifierName(type: String): String {
    if (type == ModifierAuthorEdits.TYPE) return tr("modifier.authorEdits")
    val registry = RigModifierAlgorithms.registry
    val stored = registry.storedType(type)
    if (stored != type) return tr("modifier.algorithm.version", modifierName(stored), requireNotNull(registry.defaultDefinition(type)).version)
    if (type in RigSourceModifiers.PART_TYPES) {
        return tr("settings.rig.area.$type")
    }
    ModifierPluginCatalog.algorithm(type)?.takeUnless { it.first.reference.id.startsWith("builtin.") }?.let { return it.second.name }
    return when {
        type == RigSourceModifiers.SCAFFOLD -> tr("modifier.scaffold")
        type == BendAlgorithmPlugin.TYPE -> tr("modifier.type.geometry.bend")
        '/' in type && RigLegacyBindings.find(type) == null -> type
        '/' in type -> tr("settings.rig.area.${type.substringBefore('/')}") + " · " + tr("settings.rig.base.${type.replace('/', '.')}")
        '.' in type -> tr("settings.rig.module.$type")
        else -> tr("modifier.type.$type")
    }
}

private fun modifierDescription(type: String, preset: String? = null): String? = when {
    type == "simulation" && preset in setOf("front_hair", "back_hair") -> tr("modifier.simulation.$preset.hint")
    type == "simulation" && preset == "clothing" -> tr("modifier.clothing.simulation.hint")
    type == "physics" && preset == io.github.psd2live.core.PhysicsGenerator.EYE_JELLY_ID -> tr("settings.rig.module.eye.jelly.hint")
    type == "physics" && preset == io.github.psd2live.core.PhysicsGenerator.FRONT_HAIR_ID -> tr("model.physics.frontHair.hint")
    type == "physics" && preset == io.github.psd2live.core.PhysicsGenerator.BACK_HAIR_ID -> tr("model.physics.backHair.hint")
    type == "motion" && preset != null -> if (preset.startsWith(WorkspaceModifierPlan.NATURAL_MOTION_PREFIX)) {
        tr("settings.rig.base.motion.natural.hint")
    } else {
        tr("modifier.motion.preset.hint")
    }
    type in RigSourceModifiers.PART_TYPES -> tr("settings.rig.area.$type.hint")
    '.' in type && RigLegacyBindings.find(type) != null -> tr("settings.rig.module.$type.hint")
    type in WorkspaceModifierPlan.nativeTypes -> tr("modifier.type.$type.hint")
    else -> null
}

internal class ModifierContentNameIndex(puppet: io.github.psd2live.rig.model.PuppetModel?) {
    private val meshNames = puppet?.drawables?.associate { it.id.raw to it.name }.orEmpty()
    private val deformerNames = puppet?.deformers?.associate { it.id.raw to it.name }.orEmpty()
    private val partNames = puppet?.parts?.associate { it.id.raw to it.name }.orEmpty()
    private val parameterNames = puppet?.parameters?.associate { it.id.raw to it.name }.orEmpty()

    fun nameOf(kind: String, id: String): String = when (kind) {
        "mesh" -> meshNames[id]
        "warp", "deformer" -> deformerNames[id]
        "part" -> partNames[id]
        "parameter" -> parameterNames[id]
        else -> null
    } ?: when {
        kind == "hierarchy" && id in setOf("root", "parameters") -> tr("modifier.hierarchy.$id")
        kind == "relations" && id == "parameter-links" -> tr("modifier.relation.parameters")
        kind == "relations" && id == "parameter-roles" -> tr("modifier.relation.roles")
        else -> id
    }

    fun exists(kind: String, id: String): Boolean = when (kind) {
        "mesh" -> id in meshNames
        "warp", "deformer" -> id in deformerNames
        "part" -> id in partNames
        "parameter" -> id in parameterNames
        else -> false
    }
}

internal fun contentName(state: PSD2LiveState, kind: String, id: String): String {
    val puppet = state.previewModel?.rig?.puppet
    return when (kind) {
        "mesh" -> puppet?.drawables?.singleOrNull { it.id.raw == id }?.name
        "warp", "deformer" -> puppet?.deformers?.singleOrNull { it.id.raw == id }?.name
        "part" -> puppet?.parts?.singleOrNull { it.id.raw == id }?.name
        "parameter" -> puppet?.parameters?.singleOrNull { it.id.raw == id }?.name
        else -> null
    } ?: when {
        kind == "hierarchy" && id in setOf("root", "parameters") -> tr("modifier.hierarchy.$id")
        kind == "relations" && id == "parameter-links" -> tr("modifier.relation.parameters")
        kind == "relations" && id == "parameter-roles" -> tr("modifier.relation.roles")
        else -> id
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun ModifierStackPanel(state: PSD2LiveState, vm: PSD2LiveViewModel) {
    val stack = remember(state.rigEdits.modifierStack) { RigModifierStack.fromJson(requireNotNull(state.rigEdits.modifierStack)) }
    val pluginRevision by ModifierPluginStore.shared.revision.collectAsState()
    val upgrades = remember(stack, pluginRevision) { WorkspaceModifierUpgrade.detect(stack) }
    val upgradesById = remember(upgrades) { upgrades.associateBy { it.instanceId } }
    val rawModifierReport = state.previewModel?.rig?.modifierReport
    val reports = remember(rawModifierReport) {
        rawModifierReport?.get("entries")?.jsonArray.orEmpty()
            .associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
    }
    val contentNames = remember(state.previewModel?.rig?.puppet) {
        ModifierContentNameIndex(state.previewModel?.rig?.puppet)
    }
    val colors = LocalToolColors.current
    var selectedId by remember { mutableStateOf<String?>(null) }
    var scrollToId by remember { mutableStateOf<String?>(null) }
    var scrollNonce by remember { mutableIntStateOf(0) }
    fun requestScrollTo(id: String) {
        scrollToId = id
        scrollNonce++
    }
    var page by remember { mutableIntStateOf(0) }
    var editOrder by rememberSaveable { mutableStateOf(false) }
    var updatingCodeFor by remember { mutableStateOf<RigModifierInstance?>(null) }
    var applyingRequest by remember { mutableStateOf<ModifierApplyRequest?>(null) }
    val selected = remember(stack, selectedId) {
        stack.instances.firstOrNull { it.id == selectedId } ?: stack.instances.firstOrNull()
    }
    val selectedContract = remember(stack, selected?.id, reports) {
        selected?.let { ModifierContractAnalysis.inspect(stack, it.id, reports) }
    }
    val orderHierarchy = remember(stack) { ModifierOrderHierarchy.compute(stack) }
    val enabled = !state.isBusy && !state.workspaceEditBusy && !state.editorDraftBusy
    val canSwitchStage = enabled && state.previewModel?.modifierEvaluation != null
    val canApplyAll = enabled && stack.instances.isNotEmpty()
    var listRatio by rememberSaveable { mutableFloatStateOf(0.38f) }
    val density = LocalDensity.current
    fun executeApply(targetId: String, scope: String) {
        vm.editModifier("modifier_apply", buildJsonObject {
            put("id", targetId)
            put("scope", scope)
        })
    }
    fun requestApply(targetId: String, all: Boolean = false) {
        val index = stack.instances.indexOfFirst { it.id == targetId }
        if (index < 0) return
        val plan = runCatching { ModifierApplyPlan.prepare(stack, targetId, reports, scope = "prefix") }.getOrNull()
        val canDirectApply = !all && index == 0 &&
            plan != null &&
            plan.getValue("can_apply").jsonPrimitive.boolean &&
            plan.getValue("fixed_conflicts").jsonPrimitive.int == 0 &&
            plan.getValue("disabled").jsonArray.isEmpty()
        if (canDirectApply) executeApply(targetId, "prefix") else applyingRequest = ModifierApplyRequest(targetId, all)
    }
    fun requestApplyAll() {
        val last = stack.instances.lastOrNull() ?: return
        requestApply(last.id, all = true)
    }
    Column(Modifier.fillMaxSize()) {
        val labels = listOf(tr("modifier.add"), tr("modifier.switch"), tr("modifier.apply.all"))
        PanelToolbar(labels = labels) { labelsShown ->
            Box {
                PanelToolButton(labels[0], labelsShown > 0, { vm.openModifierAddition() }, enabled, labels[0]) { IconAdd() }
                if (vm.modifierAddition?.group == null && vm.modifierAddition != null) ModifierAdditionMenu(state, vm) { newId ->
                    selectedId = newId
                    requestScrollTo(newId)
                    page = 0
                }
            }
            Box {
                PanelToolButton(labels[1], labelsShown > 1, { vm.openModifierAddition(group = true) }, enabled, labels[1]) { IconFolder() }
                if (vm.modifierAddition?.group != null) ModifierAdditionMenu(state, vm) { newId ->
                    selectedId = newId
                    requestScrollTo(newId)
                    page = 0
                }
            }
            PanelToolButton(
                label = labels[2],
                showLabel = labelsShown > 2,
                onClick = { requestApplyAll() },
                enabled = canApplyAll,
                tooltip = tr("modifier.apply.all.tooltip"),
            ) {
                IconCheck(tint = if (canApplyAll) colors.textPrimary else colors.textDisabled)
            }
            if (upgrades.isNotEmpty()) {
                Spacer(Modifier.weight(1f))
                CompactButton(
                    text = tr("modifier.upgrade.all", upgrades.size),
                    onClick = { vm.upgradeAllModifiers() },
                    enabled = enabled,
                    height = 20.dp,
                )
            }
        }
        val missingPluginIds = remember(stack, reports) {
            stack.instances.filter { inst ->
                inst.enabled && reports[inst.id]?.get("status")?.jsonPrimitive?.contentOrNull == "missing_plugin"
            }.map { it.id }
        }
        if (missingPluginIds.isNotEmpty()) {
            val canRestoreAll = missingPluginIds.any { it in upgradesById }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.warning.copy(alpha = 0.12f))
                    .padding(horizontal = Spacing.Margin, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
            ) {
                Text(
                    text = tr("modifier.recovery.banner", missingPluginIds.size),
                    style = LocalToolTypography.current.caption,
                    color = colors.warning,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (canRestoreAll) {
                    CompactButton(
                        text = tr("modifier.recovery.restoreAll"),
                        onClick = { vm.upgradeAllModifiers() },
                        enabled = enabled,
                        height = 20.dp,
                    )
                }
                CompactButton(
                    text = tr("modifier.recovery.freezeIr"),
                    onClick = { vm.freezeEvaluatedIr() },
                    enabled = enabled,
                    height = 20.dp,
                )
            }
            Divider(color = colors.divider, thickness = 1.dp)
        }
        var splitWidthPx by remember { mutableIntStateOf(0) }
        Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { if (splitWidthPx != it.width) splitWidthPx = it.width }) {
            val extent = if (splitWidthPx > 0) splitWidthPx.toFloat() else with(density) { 640.dp.toPx() }
            val minimum = (with(density) { 180.dp.toPx() } / extent).coerceAtMost(0.45f)
            val maximum = 1f - (with(density) { 180.dp.toPx() } / extent).coerceAtMost(0.4f)
            Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(listRatio.coerceIn(minimum, maximum)).fillMaxHeight()) {
                CompactTabBar(listOf(tr("modifier.mode.settings"), tr("modifier.mode.ordering")), if (editOrder) 1 else 0, { editOrder = it == 1 })
                val activeEditStage = vm.geometryEditStage
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    ModifierStackList(
                        stack = stack,
                        reports = reports,
                        vm = vm,
                        ordering = editOrder,
                        enabled = enabled,
                        selectedId = selected?.id,
                        relations = selectedContract?.relations ?: ModifierStackRelations.Empty,
                        orderHierarchy = orderHierarchy,
                        upgradesById = upgradesById,
                        activeEditStage = activeEditStage,
                        canSwitchStage = canSwitchStage,
                        scrollToId = scrollToId,
                        scrollNonce = scrollNonce,
                        onScrollHandled = { scrollToId = null },
                        onRequestApply = { requestApply(it) },
                        onInsertManualAfter = { index ->
                            vm.addManualAdjustmentStage(index = index, onCreated = { newId ->
                                selectedId = newId
                                requestScrollTo(newId)
                                page = 0
                            })
                        },
                        onExtractOverrides = { id -> vm.extractModifierOverrides(id) },
                        onLocateInOrder = { id ->
                            selectedId = id
                            editOrder = true
                            requestScrollTo(id)
                        },
                        onInspectContract = { id ->
                            selectedId = id
                            page = 2
                        },
                    ) { selectedId = it; page = 0 }
                }
                val isFinalStage = activeEditStage == "final" || activeEditStage == "auto"
                val showStageFooter = !editOrder || !isFinalStage
                if (showStageFooter) {
                    val stageSummary = when {
                        isFinalStage -> tr("editor.deformation.stage.final.anchor")
                        activeEditStage == "base" -> tr("editor.deformation.stage.base.anchor")
                        activeEditStage.startsWith("modifier:") || activeEditStage.startsWith("after:") -> {
                            val stageId = activeEditStage.substringAfter(':')
                            val idx = stack.instances.indexOfFirst { it.id == stageId }
                            val stageInst = stack.instances.getOrNull(idx)
                            val stageName = stageInst?.config?.get("name")?.jsonPrimitive?.contentOrNull
                                ?: stageInst?.let { modifierName(it.type) } ?: stageId
                            if (idx >= 0) "#${idx + 1} $stageName" else stageName
                        }
                        else -> tr("editor.deformation.stage.final.anchor")
                    }
                    var stageMenuOpen by remember { mutableStateOf(false) }
                    val footerInteraction = remember { MutableInteractionSource() }
                    val footerHovered by footerInteraction.collectIsHoveredAsState()
                    Divider(color = colors.divider, thickness = 1.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 26.dp)
                            .background(if (isFinalStage) colors.panelElevated else colors.accent.copy(alpha = 0.10f))
                            .padding(horizontal = Spacing.Gap, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                    ) {
                        Box(Modifier.weight(1f)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Corners.Control))
                                    .background(if (footerHovered && enabled) colors.controlHover else androidx.compose.ui.graphics.Color.Transparent)
                                    .hoverable(footerInteraction)
                                    .handCursor(enabled)
                                    .clickable(enabled = enabled, interactionSource = footerInteraction, indication = null) {
                                        stageMenuOpen = !stageMenuOpen
                                    }
                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                IconStageCursor(
                                    active = !isFinalStage,
                                    modifier = Modifier.size(11.dp),
                                    tint = if (isFinalStage) colors.textMuted else colors.accent,
                                )
                                Text(
                                    text = tr("modifier.stage.cursorStatus", stageSummary),
                                    style = LocalToolTypography.current.caption,
                                    color = if (isFinalStage) colors.textMuted else colors.accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                IconChevron(
                                    expanded = stageMenuOpen,
                                    modifier = Modifier.size(9.dp),
                                    tint = if (isFinalStage) colors.textMuted else colors.accent,
                                )
                            }
                            FloatingMenu(
                                expanded = stageMenuOpen,
                                onDismiss = { stageMenuOpen = false },
                                width = Dp.Unspecified,
                                alignment = Alignment.BottomStart,
                                rise = true,
                            ) {
                                MenuGlide(Modifier.width(IntrinsicSize.Max).widthIn(min = 200.dp)) {
                                    Column(Modifier.width(IntrinsicSize.Max).widthIn(min = 200.dp)) {
                                        FloatingMenuRadio(
                                            label = tr("editor.deformation.stage.final.anchor"),
                                            selected = isFinalStage,
                                            onSelect = {
                                                stageMenuOpen = false
                                                vm.changeGeometryEditStage("final")
                                            },
                                            enabled = enabled,
                                            icon = { tint -> IconPipelineTerminal(isEnd = true, modifier = Modifier.size(11.dp), tint = tint) },
                                        )
                                        FloatingMenuRadio(
                                            label = tr("editor.deformation.stage.base.anchor"),
                                            selected = activeEditStage == "base",
                                            onSelect = {
                                                stageMenuOpen = false
                                                vm.changeGeometryEditStage("base")
                                            },
                                            enabled = canSwitchStage,
                                            icon = { tint -> IconPipelineTerminal(isEnd = false, modifier = Modifier.size(11.dp), tint = tint) },
                                        )
                                        if (!editOrder) {
                                            FloatingMenuDivider()
                                            FloatingMenuRow(
                                                label = tr("modifier.menu.manageInOrder"),
                                                onClick = {
                                                    stageMenuOpen = false
                                                    editOrder = true
                                                },
                                                enabled = enabled,
                                                bar = false,
                                                icon = { tint -> IconStageCursor(active = false, modifier = Modifier.size(11.dp), tint = tint) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (!isFinalStage) {
                            CompactButton(
                                text = tr("modifier.stage.returnFinalShort"),
                                onClick = { vm.changeGeometryEditStage("final") },
                                enabled = enabled,
                                height = 22.dp,
                            )
                        }
                    }
                }
            }
            Box(Modifier.panelDivider(horizontal = true) { delta ->
                listRatio = (listRatio.coerceIn(minimum, maximum) + delta / extent).coerceIn(minimum, maximum)
            }.width(Spacing.Gap).fillMaxHeight())
            Column(Modifier.weight(1f - listRatio.coerceIn(minimum, maximum)).fillMaxHeight()) {
                if (selected == null) {
                    Box(Modifier.fillMaxSize().padding(Spacing.Margin), contentAlignment = Alignment.Center) {
                        ModifierCard(Modifier.widthIn(max = 260.dp)) {
                            Text(
                                text = tr("modifier.empty"),
                                style = LocalToolTypography.current.caption,
                                color = colors.textMuted,
                            )
                            CompactButton(
                                text = tr("modifier.add"),
                                onClick = { vm.openModifierAddition() },
                                enabled = enabled,
                                height = 22.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else key(selected.id) {
                    val foldController = remember(selected.id) { ModifierFoldController() }
                    val report = reports[selected.id]
                    val status = report?.get("status")?.jsonPrimitive?.content ?: "loading"
                    val isAppliedNode = selected.id in stack.appliedNodes
                    val applyLabel = tr(if (isAppliedNode) "modifier.apply.mergeToBase" else "modifier.apply.action")
                    val applyTooltip = tr(if (isAppliedNode) "modifier.apply.mergeToBase.tooltip" else "modifier.apply.tooltip")

                    Row(
                        modifier = Modifier.fillMaxWidth().background(colors.panelElevated),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactTabBar(
                            listOf(
                                tr("modifier.adjust"),
                                tr("modifier.targetList"),
                                tr("modifier.contract.tab"),
                                tr("modifier.info"),
                            ),
                            page,
                            { page = it },
                            modifier = Modifier.weight(1f),
                        )
                        Row(
                            modifier = Modifier.padding(start = Spacing.Gap, end = Spacing.Gap),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                        ) {
                            TooltipArea(
                                tooltip = {
                                    Surface(
                                        color = colors.panelElevated,
                                        shape = RoundedCornerShape(Corners.Control),
                                        border = BorderStroke(1.dp, colors.border),
                                        elevation = 4.dp,
                                    ) {
                                        Text(
                                            text = applyTooltip,
                                            style = LocalToolTypography.current.caption,
                                            color = colors.textPrimary,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                        )
                                    }
                                },
                                delayMillis = Motion.TooltipDelay,
                            ) {
                                CompactButton(
                                    text = applyLabel,
                                    onClick = { requestApply(selected.id) },
                                    enabled = enabled && (isAppliedNode || selected.enabled),
                                    height = 22.dp,
                                )
                            }
                            if (page != 1) {
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    PanelExpandCollapseButtons(
                                        onExpandAll = { foldController.expandAll() },
                                        onCollapseAll = { foldController.collapseAll() },
                                    )
                                }
                            }
                        }
                    }

                    CompositionLocalProvider(LocalModifierFoldController provides foldController) {
                        Column(
                            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(Spacing.Margin),
                            verticalArrangement = Arrangement.spacedBy(Spacing.Margin),
                        ) {
                            val activeDiagnostics = selectedContract?.diagnostics.orEmpty()
                            if (page != 2 && activeDiagnostics.isNotEmpty()) {
                                ModifierDiagnosticsCards(
                                    diagnostics = activeDiagnostics.filter { it.kind != ModifierDiagnosticKind.LEGACY_OVERRIDES },
                                    stack = stack,
                                    enabled = enabled,
                                    canRestorePlugin = status == "missing_plugin" && upgradesById[selected.id] != null,
                                    onApplyFix = { fix -> vm.applyModifierFix(fix, stack) },
                                    onRestorePlugin = { vm.upgradeModifier(selected.id) },
                                    onFreezeIr = { vm.freezeEvaluatedIr() },
                                    onSelectInstance = { targetId ->
                                        selectedId = targetId
                                        requestScrollTo(targetId)
                                    },
                                )
                            }
                            val missingExternalHint = selected.plugin?.let { pluginRef ->
                                state.externalOnlyPlugins.firstOrNull { hint ->
                                    !hint.installedLocally && (
                                        hint.sha256.equals(pluginRef.digest, ignoreCase = true) ||
                                            (hint.pluginId == pluginRef.id && hint.version == pluginRef.version)
                                        )
                                }
                            }
                            if (missingExternalHint != null) {
                                val hintText = buildString {
                                    append(tr("modifier.externalOnly.hint", missingExternalHint.pluginId, missingExternalHint.version))
                                    if (missingExternalHint.externalArtifactIds.isNotEmpty()) {
                                        append('\n')
                                        append(tr("modifier.externalOnly.artifacts", missingExternalHint.externalArtifactIds.joinToString(", ")))
                                    }
                                }
                                InspectorHint(hintText, warning = false)
                            }
                            when (page) {
                                0 -> {
                                    if (status == "missing_plugin") {
                                        val recoveryUpgrade = upgradesById[selected.id]
                                        InspectorHint(tr("modifier.recovery.itemHint"), warning = true)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                                            if (recoveryUpgrade != null) {
                                                CompactButton(
                                                    text = tr("modifier.recovery.restoreCurrent"),
                                                    onClick = { vm.upgradeModifier(selected.id) },
                                                    enabled = enabled,
                                                    isPrimary = true,
                                                    height = 24.dp,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            CompactButton(
                                                text = tr("modifier.recovery.freezeIr"),
                                                onClick = { vm.freezeEvaluatedIr() },
                                                enabled = enabled,
                                                height = 24.dp,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                    if (isAppliedNode) {
                                        val isAuthorStage = selected.type == ModifierAuthorEdits.TYPE
                                        InspectorHint(tr(if (isAuthorStage)
                                            "modifier.authorEdits.hint" else "modifier.applied.hint"))
                                        if (isAuthorStage) {
                                            val overrides = stack.overrides[selected.id].orEmpty()
                                            val overrideTargets = overrides.mapNotNull { it["target"]?.jsonPrimitive?.contentOrNull ?: it["id"]?.jsonPrimitive?.contentOrNull }.distinct()
                                            Text(
                                                text = tr("modifier.authorEdits.summary", overrides.size, overrideTargets.size),
                                                style = LocalToolTypography.current.caption,
                                                color = colors.textMuted,
                                            )
                                            val stageKey = "modifier:${selected.id}"
                                            val isEditingHere = vm.geometryEditStage == stageKey
                                            CompactButton(
                                                text = tr(if (isEditingHere) "modifier.stage.returnFinal" else "modifier.stage.editHere"),
                                                onClick = { vm.changeGeometryEditStage(if (isEditingHere) "final" else stageKey) },
                                                enabled = (canSwitchStage || isEditingHere) && status == "active",
                                                isPrimary = isEditingHere,
                                                height = 24.dp,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        CompactButton(
                                            text = tr("modifier.apply.mergeToBase"),
                                            onClick = { requestApply(selected.id) },
                                            enabled = enabled,
                                            height = 24.dp,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    } else {
                                        val legacyOverrides = stack.overrides[selected.id].orEmpty()
                                        if (legacyOverrides.isNotEmpty()) {
                                            InspectorHint(tr("modifier.overrides.legacyHint", legacyOverrides.size))
                                            CompactButton(
                                                text = tr("modifier.overrides.extract"),
                                                onClick = { vm.extractModifierOverrides(selected.id) },
                                                enabled = enabled,
                                                height = 24.dp,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                        ModifierSourceValues(selected, state, enabled, vm) { updatingCodeFor = it }
                                        ModifierModulePhysicsValues(selected, report, state, enabled, vm)
                                        ModifierNativeValues(selected.type, selected.config, state, enabled, vm, instanceId = selected.id) { config, captured, done ->
                                            vm.editModifier("modifier_update", buildJsonObject { put("id", selected.id); put("type", selected.type); put("config", config) }, captured, done)
                                        }
                                    }
                                }
                                1 -> {
                                    if (selected.targets.isEmpty()) {
                                        ModifierCard {
                                            Text(tr("modifier.targets.empty"), style = LocalToolTypography.current.caption, color = colors.textMuted)
                                        }
                                    } else {
                                        val groupedTargets = remember(selected.targets) { selected.targets.groupBy { it.kind } }
                                        for ((kind, targets) in groupedTargets) {
                                            RememberedModifierSection(
                                                stateKey = "${selected.id}:targets:$kind",
                                                title = tr("modifier.kind.$kind"),
                                                defaultExpanded = true,
                                                summary = tr("modifier.count", targets.size),
                                            ) {
                                                MenuGlide(Modifier.fillMaxWidth()) {
                                                    Column(Modifier.fillMaxWidth()) {
                                                        targets.forEach { target ->
                                                            key(target.kind, target.id) {
                                                                Row(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .height(24.dp)
                                                                        .glideItem(enabled = true, spanWidth = true)
                                                                        .handCursor()
                                                                        .clickable(
                                                                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                                                            indication = null,
                                                                        ) { vm.locateModifierContent(target.kind, target.id) }
                                                                        .padding(horizontal = 6.dp),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                ) {
                                                                    Text(
                                                                        text = contentNames.nameOf(target.kind, target.id),
                                                                        style = LocalToolTypography.current.caption,
                                                                        color = colors.textPrimary,
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis,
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
                                2 -> {
                                    ModifierWhiteBoxContractTab(
                                        selected = selected,
                                        contract = selectedContract,
                                        stack = stack,
                                        report = report,
                                        state = state,
                                        contentNames = contentNames,
                                        enabled = enabled,
                                        canRestorePlugin = status == "missing_plugin" && upgradesById[selected.id] != null,
                                        vm = vm,
                                        onSelectInstance = { targetId ->
                                            selectedId = targetId
                                            requestScrollTo(targetId)
                                        },
                                        onOpenTargetsTab = { page = 1 },
                                    )
                                }
                                3 -> ModifierInfoTab(selected, stack, reports, report, status)
                            }
                        }
                    }
                }
            }
        }
    }
    updatingCodeFor?.let { target ->
        ModifierCodeUpdateDialog(target, stack, state, vm) { updatingCodeFor = null }
    }
    applyingRequest?.let { req ->
        val target = stack.instances.firstOrNull { it.id == req.targetId }
        if (target == null) {
            applyingRequest = null
        } else {
            ModifierApplyDialog(
                target = target,
                stack = stack,
                reports = reports,
                enabled = enabled,
                applyAll = req.all,
                onInspectBlocker = { blockedId ->
                    applyingRequest = null
                    selectedId = blockedId
                    page = 2
                },
                onPruneOrphanedBlocker = { blockedId ->
                    vm.pruneOrphanedModifierOverrides(blockedId)
                },
                onApply = { scope ->
                    applyingRequest = null
                    executeApply(target.id, scope)
                },
                onDismiss = { applyingRequest = null },
            )
        }
    }
}
}

private data class ModifierApplyRequest(val targetId: String, val all: Boolean = false)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ModifierApplyDialog(
    target: RigModifierInstance,
    stack: RigModifierStack,
    reports: Map<String, JsonObject>,
    enabled: Boolean,
    applyAll: Boolean = false,
    onInspectBlocker: (String) -> Unit,
    onPruneOrphanedBlocker: (String) -> Unit = {},
    onApply: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val index = remember(stack, target.id) { stack.instances.indexOfFirst { it.id == target.id } }
    if (index < 0) {
        onDismiss()
        return
    }
    val targetName = target.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(target.type)
    val prefixPlan = remember(stack, target.id, reports) {
        runCatching { ModifierApplyPlan.prepare(stack, target.id, reports, scope = "prefix") }.getOrNull()
    }
    val canOfferFreezeOnly = !applyAll && index > 0 && target.id !in stack.appliedNodes && target.enabled
    val selectedPlan = remember(stack, target.id, reports, canOfferFreezeOnly) {
        if (!canOfferFreezeOnly) null
        else runCatching { ModifierApplyPlan.prepare(stack, target.id, reports, scope = "selected") }.getOrNull()
    }
    val canApplyPrefix = prefixPlan?.get("can_apply")?.jsonPrimitive?.boolean == true
    val canApplySelected = selectedPlan?.get("can_apply")?.jsonPrimitive?.boolean == true
    fun instanceLabel(id: String): String {
        val inst = stack.instances.firstOrNull { it.id == id } ?: return id
        return inst.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(inst.type)
    }
    val consumedEntries = prefixPlan?.get("consumed_entries")?.jsonArray.orEmpty().map { it.jsonObject }
    val retiredPlugins = prefixPlan?.get("retired_plugins")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val materialized = prefixPlan?.get("materialized")?.jsonArray.orEmpty().map { instanceLabel(it.jsonPrimitive.content) }
    val disabled = prefixPlan?.get("disabled")?.jsonArray.orEmpty().map { instanceLabel(it.jsonPrimitive.content) }
    val retainedCount = prefixPlan?.get("retained")?.jsonArray?.size ?: 0
    val bakedOverrides = prefixPlan?.get("baked_overrides")?.jsonPrimitive?.int ?: 0
    val dormantOverrides = prefixPlan?.get("dormant_overrides")?.jsonPrimitive?.int ?: 0
    val fixedConflicts = prefixPlan?.get("fixed_conflicts")?.jsonPrimitive?.int ?: 0
    val blockers = prefixPlan?.get("blockers")?.jsonArray.orEmpty()

    Dialog(onDismissRequest = onDismiss) {
        ModalPanel(
            modifier = Modifier.width(440.dp),
            title = tr(if (applyAll) "modifier.apply.all" else "modifier.apply.dialog.title"),
            subtitle = if (applyAll) null else targetName,
            onDismiss = onDismiss,
            tone = if (!canApplyPrefix) ModalTone.WARNING else ModalTone.NONE,
            onConfirm = if (enabled && canApplyPrefix) {
                { onApply("prefix") }
            } else null,
            footerStart = if (canOfferFreezeOnly) {
                {
                    TooltipArea(
                        tooltip = {
                            Surface(
                                color = colors.panelElevated,
                                shape = RoundedCornerShape(Corners.Control),
                                border = BorderStroke(1.dp, colors.border),
                                elevation = 4.dp,
                            ) {
                                Text(
                                    text = tr("modifier.apply.selectedHint"),
                                    style = typography.caption,
                                    color = colors.textPrimary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                )
                            }
                        },
                        delayMillis = Motion.TooltipDelay,
                    ) {
                        CompactButton(
                            text = tr("modifier.apply.freezeOnly"),
                            onClick = { onApply("selected") },
                            enabled = enabled && canApplySelected,
                        )
                    }
                }
            } else null,
            footer = {
                CompactButton(
                    text = tr("action.cancel"),
                    onClick = onDismiss,
                )
                CompactButton(
                    text = if (index > 0) tr("modifier.apply.confirmPrefix", index + 1) else tr("modifier.apply.confirm"),
                    onClick = { onApply("prefix") },
                    enabled = enabled && canApplyPrefix,
                    isPrimary = true,
                )
            },
        ) {
            Text(
                text = when {
                    applyAll -> tr("modifier.apply.dialog.descAll", stack.instances.size)
                    index > 0 -> tr("modifier.apply.dialog.descPrefix", targetName, index)
                    else -> tr("modifier.apply.dialog.descSingle", targetName)
                },
                style = typography.caption,
                color = colors.textPrimary,
            )
            Text(
                text = tr("modifier.apply.dialog.physicalExitHint"),
                style = typography.caption,
                color = colors.textMuted,
            )
            if (prefixPlan != null) {
                ModifierCard {
                    if (consumedEntries.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            for (row in consumedEntries.take(8)) {
                                val entryId = row.getValue("id").jsonPrimitive.content
                                val roleWire = row.getValue("role").jsonPrimitive.content
                                val entryEnabled = row.getValue("enabled").jsonPrimitive.boolean
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                                ) {
                                    Text(
                                        text = instanceLabel(entryId),
                                        style = typography.caption,
                                        color = if (entryEnabled) colors.textPrimary else colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    ModifierRolePill(roleWire)
                                }
                            }
                            if (consumedEntries.size > 8) {
                                Text(
                                    text = tr("modifier.count", consumedEntries.size),
                                    style = typography.caption,
                                    color = colors.textMuted,
                                )
                            }
                        }
                    } else if (materialized.isNotEmpty()) {
                        Text(
                            text = tr("modifier.apply.dialog.bakeList", materialized.joinToString("、")),
                            style = typography.caption,
                            color = colors.textPrimary,
                        )
                    }
                    if (disabled.isNotEmpty()) {
                        Text(
                            text = tr("modifier.apply.dialog.disabledList", disabled.joinToString("、")),
                            style = typography.caption,
                            color = colors.textMuted,
                        )
                    }
                    if (retainedCount > 0) {
                        Text(
                            text = tr("modifier.apply.dialog.retainedCount", retainedCount),
                            style = typography.caption,
                            color = colors.textMuted,
                        )
                    }
                    if (bakedOverrides > 0 || dormantOverrides > 0) {
                        Text(
                            text = tr("modifier.apply.corrections", bakedOverrides, dormantOverrides),
                            style = typography.caption,
                            color = colors.textMuted,
                        )
                    }
                    if (retiredPlugins.isNotEmpty()) {
                        Text(
                            text = tr("modifier.apply.dialog.retiredPlugins", retiredPlugins.size, retiredPlugins.joinToString(", ")),
                            style = typography.caption,
                            color = colors.accent,
                        )
                    }
                }
            }
            if (fixedConflicts > 0) {
                InspectorHint(tr("modifier.apply.fixedConflicts"), warning = true)
            }
            if (!canApplyPrefix) {
                InspectorHint(tr("modifier.apply.blocked"), warning = true)
                for (value in blockers) {
                    val blocker = value.jsonObject
                    val blockedId = blocker.getValue("id").jsonPrimitive.content
                    val reason = blocker.getValue("reason").jsonPrimitive.content
                    val label = instanceLabel(blockedId)
                    val explanation = when (reason) {
                        "already_applied", "override_orphaned" -> tr("modifier.apply.$reason")
                        "missing_report" -> tr("modifier.status.loading")
                        else -> tr("modifier.status.$reason")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompactButton(
                            text = tr("modifier.apply.inspect", label, explanation),
                            onClick = { onInspectBlocker(blockedId) },
                            height = 24.dp,
                            modifier = Modifier.weight(1f),
                        )
                        if (reason == "override_orphaned") {
                            CompactButton(
                                text = tr("modifier.fix.pruneOrphanedShort"),
                                onClick = { onPruneOrphanedBlocker(blockedId) },
                                enabled = enabled,
                                isPrimary = true,
                                height = 24.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun formatVersionRange(range: ModifierPluginVersionRange): String = when {
    range.exact != null -> "= ${range.exact}"
    range.minimum != null && range.maximum != null -> ">= ${range.minimum}, < ${range.maximum}"
    range.minimum != null -> ">= ${range.minimum}"
    range.maximum != null -> "< ${range.maximum}"
    else -> "*"
}

@Composable
private fun ModifierInfoTab(
    instance: RigModifierInstance,
    stack: RigModifierStack,
    reports: Map<String, JsonObject>,
    report: JsonObject?,
    status: String,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val pluginRevision by ModifierPluginStore.shared.revision.collectAsState()
    val (installedPlugin, algorithm, resolution) = remember(
        instance.id,
        instance.type,
        instance.version,
        instance.plugin,
        pluginRevision,
    ) {
        val store = ModifierPluginStore.shared
        val packages = store.runnablePackages()
        val devArtifact = instance.plugin?.let(PluginDevArtifactStore::resolve)
        val installed = instance.plugin?.let { ref -> packages.firstOrNull { it.reference == ref } }
            ?: ModifierPluginCatalog.algorithm(instance.type, instance.version, store)?.first
            ?: ModifierPluginCatalog.algorithm(instance.type, store = store)?.first
        val alg = (installed?.manifest ?: devArtifact?.manifest)?.algorithms?.firstOrNull {
            it.version == instance.version && (it.type == instance.type || instance.type in it.aliases)
        } ?: ModifierPluginCatalog.algorithm(instance.type, instance.version, store)?.second
            ?: ModifierPluginCatalog.algorithm(instance.type, store = store)?.second
        val res = (instance.plugin ?: installed?.reference)?.let { store.resolution(it) }
        Triple(installed, alg, res)
    }

    val pluginId = instance.plugin?.id ?: installedPlugin?.reference?.id
    val pluginVersion = instance.plugin?.version ?: installedPlugin?.reference?.version
    val isBuiltin = pluginId == null || pluginId.startsWith("builtin.")
    val isEmbedded = remember(instance.plugin, pluginRevision) {
        instance.plugin?.let { ModifierPluginStore.shared.resolveEmbeddedPlugin(it)?.isRunnable == true } == true
    }
    val description = modifierDescription(instance.type, instance.config["id"]?.jsonPrimitive?.contentOrNull)

    RememberedModifierSection(
        stateKey = "${instance.id}:info:plugin",
        title = tr("modifier.info.plugin"),
        defaultExpanded = true,
    ) {
        InspectorFormRow(tr("modifier.info.status")) {
            ModifierStatusBadge(status)
        }
        InspectorFormRow(tr("modifier.info.source")) {
            Text(
                text = tr(
                    when {
                        isEmbedded -> "modifier.info.source.embedded"
                        isBuiltin -> "modifier.info.source.builtin"
                        else -> "modifier.info.source.external"
                    },
                ),
                style = typography.caption,
                color = colors.textPrimary,
            )
        }
        if (installedPlugin != null && !isBuiltin) {
            InspectorFormRow(tr("modifier.info.plugin")) {
                Text(
                    text = installedPlugin.manifest.name,
                    style = typography.caption,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (pluginId != null) {
            InspectorFormRow(tr("modifier.info.pluginId")) {
                Text(
                    text = pluginId,
                    style = typography.caption,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (pluginVersion != null) {
            InspectorFormRow(tr("modifier.info.pluginVersion")) {
                Text(
                    text = pluginVersion,
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        InspectorFormRow(tr("modifier.info.algorithmVersion")) {
            Text(
                text = "v${instance.version}",
                style = typography.caption,
                color = colors.textPrimary,
            )
        }
        if (description != null) {
            InspectorHint(description)
        }
    }

    val pluginDeps = installedPlugin?.manifest?.dependencies.orEmpty()
    val missingDeps = report?.get("missing_dependencies")?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    val requires = algorithm?.requires.orEmpty()
    val provides = algorithm?.provides.orEmpty()
    val resolutionIssues = resolution?.issues.orEmpty()

    RememberedModifierSection(
        stateKey = "${instance.id}:info:dependencies",
        title = tr("modifier.info.dependencies"),
        defaultExpanded = true,
    ) {
        for (dep in pluginDeps) {
            InspectorFormRow(dep.id) {
                Text(
                    text = formatVersionRange(dep.version),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        for (issue in resolutionIssues) {
            InspectorHint(issue, warning = true)
        }
        if (requires.isNotEmpty()) {
            InspectorFormRow(tr("modifier.info.requires")) {
                Text(
                    text = requires.joinToString(),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        if (provides.isNotEmpty()) {
            InspectorFormRow(tr("modifier.info.provides")) {
                Text(
                    text = provides.joinToString(),
                    style = typography.caption,
                    color = colors.textMuted,
                )
            }
        }
        if (missingDeps.isNotEmpty()) {
            InspectorHint(tr("modifier.dependencies", missingDeps.joinToString()), warning = true)
        }
        if (pluginDeps.isEmpty() && requires.isEmpty() && provides.isEmpty() && missingDeps.isEmpty() && resolutionIssues.isEmpty()) {
            Text(
                text = tr("modifier.info.noDependencies"),
                style = typography.caption,
                color = colors.textMuted,
            )
        }
    }

    val stackConflict = remember(stack, reports, instance.id) {
        ModifierConflictAnalysis.stackConflicts(stack, reports)[instance.id] ?: ModifierConflict.NONE
    }
    val declaredConflicts = installedPlugin?.manifest?.conflicts.orEmpty()
    val overrideIssues = report?.get("override_issues")?.jsonArray.orEmpty().mapNotNull {
        it.jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: it.jsonObject["kind"]?.jsonPrimitive?.contentOrNull
    }

    RememberedModifierSection(
        stateKey = "${instance.id}:info:conflicts",
        title = tr("modifier.info.conflicts"),
        defaultExpanded = true,
    ) {
        if (stackConflict.severity != ModifierConflictSeverity.NONE) {
            val conflictText = stackConflict.messageKey?.let { tr(it) } ?: tr("modifier.status.$status")
            Text(
                text = conflictText,
                style = typography.caption,
                color = if (stackConflict.severity == ModifierConflictSeverity.HARD) colors.error else colors.warning,
            )
        }
        for (conflict in declaredConflicts) {
            InspectorFormRow(conflict.id) {
                Text(
                    text = formatVersionRange(conflict.version),
                    style = typography.caption,
                    color = colors.textPrimary,
                )
            }
        }
        for (issue in overrideIssues) {
            InspectorHint(issue, warning = true)
        }
        if (stackConflict.severity == ModifierConflictSeverity.NONE && declaredConflicts.isEmpty() && overrideIssues.isEmpty()) {
            Text(
                text = tr("modifier.info.noConflicts"),
                style = typography.caption,
                color = colors.textMuted,
            )
        }
    }
}

@Composable
internal fun ModifierDependencies(instance: RigModifierInstance, stack: RigModifierStack, enabled: Boolean, vm: PSD2LiveViewModel) {
    val spec = RigLegacyBindings.find(instance.type) ?: return
    val capabilities = stack.appliedCapabilities + stack.instances.take(stack.index(instance.id)).map { it.capability() }
    val providers = runCatching { RigLegacyBindings.providers(instance) }.getOrElse { return }
    for ((type, selected) in providers) {
        val candidates = capabilities.filter { cap -> RigModifierAlgorithms.registry.provides(cap, type) && cap.id != null && instance.targets.all { it in cap.targets } &&
            (type == RigSourceModifiers.SCAFFOLD || cap.config["scaffold"] == instance.config["scaffold"]) }
        val ids = (listOf(selected) + candidates.mapNotNull { it.id }).distinct()
        InspectorFormRow(modifierName(type)) {
            CompactDropdown(ids, selected, { next ->
                if (next != selected) {
                    val field = when (type) { RigSourceModifiers.SCAFFOLD -> "scaffold"; spec.module?.base -> "base"; else -> "dependencies" }
                    val value = if (field == "dependencies") JsonObject(instance.config[field]?.jsonObject.orEmpty() + (type to JsonPrimitive(next))) else JsonPrimitive(next)
                    vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type); put("config", JsonObject(instance.config + (field to value))) })
                }
            }, itemLabel = { id ->
                if (candidates.none { it.id == id }) tr("modifier.provider.missing", id) else stack.instances.firstOrNull { it.id == id }?.let { provider ->
                    provider.config["name"]?.jsonPrimitive?.contentOrNull ?: "${modifierName(provider.type)} · ${stack.index(id) + 1}"
                } ?: modifierName(type)
            }, itemEnabled = { id -> candidates.any { it.id == id } }, enabled = enabled, height = 20.dp, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ModifierModulePhysicsValues(instance: RigModifierInstance, report: JsonObject?, state: PSD2LiveState, enabled: Boolean, vm: PSD2LiveViewModel) {
    val hasPhysics = RigLegacyBindings.find(instance.type)?.hasPhysics == true ||
        instance.type in setOf(RigSourceModifiers.EYE, RigSourceModifiers.BROW, RigSourceModifiers.BODY, RigSourceModifiers.HAIR)
    if (!hasPhysics || report?.get("status")?.jsonPrimitive?.content != "active") return
    val rig = state.previewModel?.rig?.modifierOutput ?: return
    val groups = rig.physics.groups.associateBy { it.id }
    val candidates = report.getValue("contributions").jsonArray.mapNotNull { raw ->
        val item = raw.jsonObject
        val slot = item["physics_slot"]?.jsonPrimitive?.content ?: return@mapNotNull null
        val group = groups[item.getValue("id").jsonPrimitive.content] ?: return@mapNotNull null
        slot to group
    }
    RememberedModifierSection(
        stateKey = "${instance.id}:modulePhysics",
        title = tr("swing.physics"),
        defaultExpanded = false,
        summary = tr("modifier.count", candidates.size),
    ) {
        candidates.forEach { (slot, actual) ->
            RememberedModifierSection(
                stateKey = "${instance.id}:modulePhysics:$slot",
                title = actual.name,
                defaultExpanded = true,
                level = 1,
            ) {
                ModifierNativeValues("physics", io.github.psd2live.core.Physics3Json.setting(actual).toJson(), state, enabled, vm,
                    editName = actual.id == instance.outputId("physics:$slot"), instanceId = "${instance.id}:physics:$slot") { next, expected, done ->
                    val overrides = JsonObject(instance.config["physics"]?.jsonObject.orEmpty() + (slot to next))
                    vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type)
                        put("config", JsonObject(instance.config + ("physics" to overrides))) }, expected, done)
                }
            }
        }
    }
}

@Composable
private fun ModifierSourceValues(
    instance: RigModifierInstance,
    state: PSD2LiveState,
    enabled: Boolean,
    vm: PSD2LiveViewModel,
    onUpdateCode: (RigModifierInstance) -> Unit,
) {
    if (instance.plugin?.let { !it.id.startsWith("builtin.") } == true) {
        RememberedModifierSection(
            stateKey = "${instance.id}:plugin",
            title = modifierName(instance.type),
            defaultExpanded = true,
        ) {
            ModifierPluginValues(instance, enabled, vm)
            Spacer(Modifier.height(6.dp))
            CompactButton(
                text = tr("modifier.plugin.updateCode"),
                onClick = { onUpdateCode(instance) },
                enabled = enabled,
                height = 22.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }
    if (instance.type == BendAlgorithmPlugin.TYPE) {
        RememberedModifierSection(stateKey = "${instance.id}:geometry", title = modifierName(instance.type), defaultExpanded = true) {
            ModifierPluginValues(instance, enabled, vm)
        }
        return
    }
    if (instance.type == RigSourceModifiers.SCAFFOLD) {
        RememberedModifierSection(
            stateKey = "${instance.id}:scaffold",
            title = tr("modifier.scaffold"),
            defaultExpanded = true,
        ) {
            InspectorFormRow(tr("model.deformer.featureDisplacement"), labelWidth = 110.dp) {
                CompactCheckbox(instance.config["featureDisplacement"]?.jsonPrimitive?.booleanOrNull == true, { value ->
                    vm.editModifier("modifier_update", buildJsonObject {
                        put("id", instance.id); put("type", instance.type)
                        put("config", JsonObject(instance.config + ("featureDisplacement" to JsonPrimitive(value))))
                    })
                }, enabled = enabled)
            }
            for ((key, label) in listOf("frontHairSway" to "modifier.frontHairSway", "backHairSway" to "modifier.backHairSway")) {
                InspectorFormRow(tr(label), labelWidth = 110.dp) {
                    CompactCheckbox(instance.config[key]?.jsonPrimitive?.booleanOrNull != false, { value ->
                        vm.editModifier("modifier_update", buildJsonObject {
                            put("id", instance.id); put("type", instance.type)
                            put("config", JsonObject(instance.config + (key to JsonPrimitive(value))))
                        })
                    }, enabled = enabled)
                }
            }
        }
        return
    }
    if (instance.type in setOf(RigSourceModifiers.EYE, RigSourceModifiers.BROW, RigSourceModifiers.MOUTH, RigSourceModifiers.FACE, RigSourceModifiers.BODY, RigSourceModifiers.HAIR)) {
        ModifierPartValues(instance, state, enabled, vm)
        return
    }
    if (RigLegacyBindings.find(instance.type) != null) {
        RememberedModifierSection(
            stateKey = "${instance.id}:binding",
            title = modifierName(instance.type),
            defaultExpanded = true,
        ) {
            ModifierBindingValues(instance, enabled, vm) { config ->
                WorkspaceDocumentOperation("modifier_update", buildJsonObject {
                    put("id", instance.id); put("type", instance.type); put("config", config)
                })
            }
            if (instance.type == "mouth/fitted") ClosedMouthVisibilitySection(instance, state, enabled, vm) { config, expected, done ->
                vm.editModifier("modifier_update", buildJsonObject { put("id", instance.id); put("type", instance.type); put("config", config) }, expected, done)
            }
        }
    }
}

@Composable
internal fun ModifierBehaviorPreview(type: String, version: Int? = null) {
    val algorithm = remember(type, version) {
        (version?.let { ModifierPluginCatalog.algorithm(type, it) } ?: ModifierPluginCatalog.algorithm(type))?.second
    } ?: return
    if (algorithm.creates.isEmpty() && algorithm.modifies.isEmpty()) return
    val colors = LocalToolColors.current
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (algorithm.creates.isNotEmpty()) {
            Text(tr("modifier.behavior.creates", algorithm.creates.joinToString()), color = colors.textMuted,
                style = LocalToolTypography.current.caption)
        }
        if (algorithm.modifies.isNotEmpty()) {
            Text(tr("modifier.behavior.modifies", algorithm.modifies.joinToString()), color = colors.textMuted,
                style = LocalToolTypography.current.caption)
        }
    }
}

internal fun unit(unit: RigTuning.Unit): String = when (unit) {
    RigTuning.Unit.DEGREES -> "°"
    RigTuning.Unit.PERCENT -> "%"
    RigTuning.Unit.TORSO_LENGTHS -> tr("settings.unit.x")
    RigTuning.Unit.PIXELS -> tr("settings.unit.px")
}

/** Keep each continuous field local; submit its final value once against the state captured on press/focus. */
@Composable
internal fun ModifierNumber(label: String, value: Float, range: ClosedFloatingPointRange<Float>, unit: String, enabled: Boolean,
                           vm: PSD2LiveViewModel, integer: Boolean = false, commit: (Float, String?, (String?) -> Unit) -> Unit) {
    var draft by remember { mutableFloatStateOf(value) }
    var editing by remember { mutableStateOf(false) }
    val actualValue by rememberUpdatedState(value)
    var expected by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(value) { if (!editing) draft = value }
    val start = { if (!editing) { editing = true; expected = vm.modifierEditState() } }
    val finish = { if (editing) { editing = false; if (draft != value) commit(draft, expected) { if (!editing) draft = actualValue } } }
    InspectorFormRow(label) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
        CompactSlider(draft, { draft = if (integer) kotlin.math.round(it) else it }, start, finish, valueRange = range, enabled = enabled, modifier = Modifier.weight(1f))
        CompactNumberSpinner(draft.toDouble(), { draft = if (integer) kotlin.math.round(it).toFloat() else it.toFloat() }, min = range.start.toDouble(), max = range.endInclusive.toDouble(),
            decimals = if (integer || unit == "%") 0 else 2, unit = unit, enabled = enabled, height = 20.dp, modifier = Modifier.width(68.dp), onEditStart = start, onEditEnd = finish)
    }
    }
}

@Composable
internal fun ModifierContributions(report: JsonObject, state: PSD2LiveState, vm: PSD2LiveViewModel) {
    val colors = LocalToolColors.current
    val reportId = report.getValue("id").jsonPrimitive.content
    val contentNames = remember(state.previewModel?.rig?.puppet) {
        ModifierContentNameIndex(state.previewModel?.rig?.puppet)
    }
    val groupedContributions = remember(report) {
        report.getValue("contributions").jsonArray.map { it.jsonObject }
            .groupBy { it.getValue("kind").jsonPrimitive.content }
    }
    for ((kind, items) in groupedContributions) {
        RememberedModifierSection(
            stateKey = "$reportId:contrib:$kind",
            title = tr("modifier.kind.$kind"),
            defaultExpanded = false,
            summary = tr("modifier.count", items.size),
        ) {
            items.forEach { item ->
                val id = item.getValue("id").jsonPrimitive.content
                val mask = item["mask"]?.jsonObject
                val target = mask?.getValue("target")?.jsonPrimitive?.content
                val label = if (mask != null) tr("modifier.relation.mask", item["name"]?.jsonPrimitive?.content ?: contentNames.nameOf("mesh", target!!))
                    else item["name"]?.jsonPrimitive?.content ?: contentNames.nameOf(kind, id)
                val present = if (mask != null) contentNames.exists("mesh", target!!)
                    else contentNames.exists(kind, id)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    Text(tr("modifier.change.${item.getValue("change").jsonPrimitive.content}"), color = colors.textMuted, style = LocalToolTypography.current.caption)
                    if (present) CompactButton(label, { vm.locateModifierContent(if (mask != null) "mesh" else kind, target ?: id) }, height = 20.dp, modifier = Modifier.weight(1f))
                    else Text(label, color = colors.textPrimary, style = LocalToolTypography.current.caption, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (mask != null) Column(Modifier.fillMaxWidth().padding(start = Spacing.Margin), verticalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    for (stage in listOf("before", "after")) {
                        val sources = mask.getValue(stage).jsonArray.map { it.jsonPrimitive.content }
                        Text(tr("modifier.relation.$stage") + if (mask.getValue(stage + "_inverted").jsonPrimitive.boolean) " · " + tr("inspector.invertMask") else "",
                            color = colors.textMuted, style = LocalToolTypography.current.caption)
                        if (sources.isEmpty()) Text(tr("modifier.relation.none"), color = colors.textMuted, style = LocalToolTypography.current.caption)
                        sources.forEach { source ->
                            if (state.previewModel?.rig?.puppet?.drawables?.any { it.id.raw == source } == true)
                                CompactButton(contentName(state, "mesh", source), { vm.locateModifierContent("mesh", source) }, height = 20.dp)
                            else Text(source, color = colors.textPrimary, style = LocalToolTypography.current.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
    val forms = report.getValue("owned_keyforms").jsonArray
    if (forms.isNotEmpty()) {
        RememberedModifierSection(
            stateKey = "$reportId:keyforms",
            title = tr("modifier.keyforms"),
            defaultExpanded = false,
            summary = tr("modifier.count", forms.size),
        ) {
            forms.forEach { element -> val form = element.jsonObject
                val kind = form.getValue("kind").jsonPrimitive.content; val id = form.getValue("id").jsonPrimitive.content
                CompactButton("${form["object_name"]?.jsonPrimitive?.content ?: contentName(state, kind, id)} · ${form["parameter_name"]?.jsonPrimitive?.content ?: contentName(state, "parameter", form.getValue("parameter").jsonPrimitive.content)}" +
                    (form["key"]?.jsonObject?.let { key -> " · " + key.entries.joinToString { (parameter, value) -> contentName(state, "parameter", parameter) + ": " + value.jsonPrimitive.content } } ?: "") +
                    (form["channel"]?.let { channel ->
                        val name = when (val raw = channel.jsonPrimitive.content) { "draw_order" -> "drawOrder"; "multiply_color" -> "multiplyColor"; "screen_color" -> "screenColor"; else -> raw }
                        " · ${tr("keyform.channel.$name")}"
                    } ?: ""), { vm.locateModifierContent(kind, id) }, height = 20.dp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    val overrideIssues = report.getValue("override_issues").jsonArray
    if (overrideIssues.isNotEmpty()) {
        ModifierCard {
            overrideIssues.forEach { raw -> val issue = raw.jsonObject
                Text(tr("modifier.override.${issue.getValue("kind").jsonPrimitive.content}", issue.getValue("target").jsonPrimitive.content), color = colors.warning, style = LocalToolTypography.current.caption)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ModifierAdditionMenu(
    state: PSD2LiveState,
    vm: PSD2LiveViewModel,
    onManualStageCreated: (String) -> Unit = {},
) {
    val dialog = vm.modifierAddition ?: return
    val groups = dialog.group != null
    if (groups) {
        val currentStack = remember(state.rigEdits.modifierStack) {
            state.rigEdits.modifierStack?.let { RigModifierStack.fromJson(it) }
        }
        ModifierPresetMenu(state, currentStack, dialog, vm)
        return
    }
    val pluginRevision by ModifierPluginStore.shared.revision.collectAsState()
    val externalPlugins = remember(pluginRevision, dialog.targets) {
        ModifierPluginStore.shared.runnablePackages()
            .filter { !it.reference.id.startsWith("builtin.") && ModifierPluginStore.shared.resolution(it.reference).available }
            .flatMap { it.manifest.algorithms }
            .filter { algorithm -> dialog.targets.all { it.kind in algorithm.targets } }
            .map { it.type }
            .distinct()
    }
    val isMeshTarget = remember(dialog.targets) { dialog.targets.all { it.kind == "mesh" } }
    val available = remember(isMeshTarget, externalPlugins) {
        val builtins = if (isMeshTarget) {
            (WorkspaceModifierPlan.sourceTypes + listOf("swing", "physics", "simulation", BendAlgorithmPlugin.TYPE))
                .filterNot { it == RigSourceModifiers.SCAFFOLD }
                .filter { ModifierPluginStore.shared.builtinsEnabled() }
        } else {
            listOf("swing").filter { ModifierPluginStore.shared.builtinsEnabled() }
        }
        (builtins + externalPlugins).distinct()
    }
    val foldedLegacyUiTypes = remember {
        ModifierPartConfig.features.values.flatMapTo(HashSet()) { it.values } + setOf(
            "eye/fitted", "eye/legacy",
            "brow/fitted", "brow/legacy",
            "mouth/fitted", "mouth/legacy",
            "face/fitted", "face/legacy", "face.depth-turn",
            "body/legacy",
            "hair/chains", "hair/legacy",
        )
    }
    val hideFoldedLegacy = RigSourceModifiers.PART_TYPES.any { it in available }
    val visibleAvailable = available.filter { type ->
        (state.previewModel?.let { !dialog.availability(it, type).hidden } != false) &&
            (!hideFoldedLegacy || type !in foldedLegacyUiTypes)
    }
    fun category(type: String): String = when {
        type in WorkspaceModifierPlan.nativeTypes -> "advanced"
        type in RigSourceModifiers.PART_TYPES -> type
        else -> RigLegacyBindings.find(RigModifierAlgorithms.registry.storedType(type))?.area ?: "plugins"
    }
    fun categoryName(id: String): String = when (id) {
        "advanced" -> tr("modifier.advanced")
        "plugins" -> tr("plugins.title")
        "custom_extension" -> tr("modifier.customExtension")
        else -> tr("settings.rig.area.$id")
    }
    data class CustomExtensionEntry(
        val artifact: PluginDevArtifact,
        val packageRef: ModifierPluginReference,
        val algorithm: ModifierPluginAlgorithm,
    )
    val customExtensions = remember(pluginRevision, dialog.targets) {
        PluginDevArtifactStore.list().flatMap { artifact ->
            artifact.manifest.algorithms
                .filter { alg -> dialog.targets.all { it.kind in alg.targets } }
                .mapNotNull { alg ->
                    val pkgRef = artifact.packages.firstOrNull { it.id == artifact.manifest.id }
                        ?: artifact.packages.firstOrNull()
                        ?: return@mapNotNull null
                    CustomExtensionEntry(artifact, pkgRef, alg)
                }
        }
    }
    data class AddRow(
        val type: String,
        val preset: String?,
        val label: String,
        val description: String?,
        val count: Int,
        val conflict: ModifierConflict,
        val customExtension: CustomExtensionEntry? = null,
        val isManualStage: Boolean = false,
    )
    fun rowsFor(cat: String): List<AddRow> {
        val rows = mutableListOf<AddRow>()
        if (cat == "advanced") {
            rows += AddRow(
                type = ModifierAuthorEdits.TYPE,
                preset = null,
                label = tr("modifier.authorEdits"),
                description = tr("modifier.authorEdits.add.tooltip"),
                count = 0,
                conflict = ModifierConflict.NONE,
                isManualStage = true,
            )
        }
        fun add(type: String, preset: String?, label: String) {
            val availability = state.previewModel?.let { dialog.availability(it, type, preset) }
            val conflict = state.previewModel?.let { ModifierConflictAnalysis.additionConflict(it, dialog.targets, type, preset) } ?: ModifierConflict.NONE
            if (availability?.hidden != true || conflict.severity == ModifierConflictSeverity.HARD) {
                rows += AddRow(type, preset, label, modifierDescription(type, preset), availability?.existingCount ?: 0, conflict)
            }
        }
        if (isMeshTarget && cat == "outfit") {
            add("simulation", "clothing", tr("modifier.clothing.simulation"))
        }
        if (isMeshTarget && cat == "hair") {
            for (preset in listOf("front_hair", "back_hair")) {
                add("simulation", preset, tr("modifier.simulation.$preset"))
            }
        }
        if (isMeshTarget && cat in setOf("hair", "eye")) {
            WorkspaceModifierPlan.physicsPresets().filter { preset ->
                (preset.id == io.github.psd2live.core.PhysicsGenerator.EYE_JELLY_ID) == (cat == "eye")
            }.forEach { preset ->
                add("physics", preset.id, preset.name)
            }
        }
        if (isMeshTarget && cat == "motion") {
            state.previewModel?.let(WorkspaceModifierPlan::selectableMotionPresets).orEmpty().forEach { preset ->
                val name = preset.removePrefix(WorkspaceModifierPlan.NATURAL_MOTION_PREFIX)
                val label = if (name == preset) builtinMotionTitle(name) else "${tr("settings.rig.base.motion.natural")} · ${builtinMotionTitle(name)}"
                add("motion", preset, label)
            }
        }
        if (cat == "custom_extension") {
            customExtensions.forEach { ext ->
                rows += AddRow(
                    type = ext.algorithm.type,
                    preset = ext.artifact.artifactId,
                    label = "${ext.algorithm.name} (${ext.packageRef.version})",
                    description = ext.artifact.manifest.name.takeIf { it.isNotBlank() } ?: ext.packageRef.id,
                    count = 0,
                    conflict = ModifierConflict.NONE,
                    customExtension = ext,
                )
            }
            return rows
        }
        visibleAvailable.filter { category(it) == cat }.forEach { type ->
            add(type, null, modifierName(type))
        }
        return rows
    }
    val categoryOrder = listOf("face", "eye", "brow", "mouth", "body", "hair", "outfit", "expression", "motion", "advanced", "plugins", "custom_extension")
    val rowsByCategory = categoryOrder.associateWith(::rowsFor).filterValues { it.isNotEmpty() }
    val categories = rowsByCategory.keys.toList()
    var selectedCategory by remember(categories) {
        mutableStateOf(dialog.type?.let(::category)?.takeIf { it in rowsByCategory })
    }
    var selectedRow by remember { mutableStateOf<AddRow?>(null) }
    val activeRows = selectedCategory?.let { rowsByCategory[it] }.orEmpty()
    val activeType = dialog.type ?: selectedRow?.type
    val activePreset = if (dialog.type != null) dialog.preset else selectedRow?.preset
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val paneHeight = 320.dp
    PressMenu(expanded = true, press = Offset.Zero,
        onDismissRequest = { if (!dialog.committing) vm.dismissModifierAddition() },
        preferredMaxWidth = 540.dp) {
        val opensLeft = LocalMenuOpensLeft.current
        val categoryColumn: @Composable () -> Unit = {
            GlidingColumn(Modifier.width(108.dp).heightIn(max = paneHeight).verticalScroll(rememberScrollState()), categories.size,
                highlights = { !dialog.committing },
                onHover = { if (!dialog.committing) selectedCategory = categories[it] }) { index ->
                val id = categories[index]
                FloatingMenuRow(categoryName(id), { selectedCategory = id }, selected = selectedCategory == id, bar = false,
                    enabled = !dialog.committing)
            }
        }
        val itemColumn: @Composable () -> Unit = {
            val cat = selectedCategory
            if (cat != null) {
                key(cat) {
                    GlidingColumn(Modifier.width(188.dp).heightIn(max = paneHeight).verticalScroll(rememberScrollState()), activeRows.size,
                        highlights = { !dialog.committing },
                        onHover = { index ->
                            val row = activeRows[index]
                            if (!dialog.committing && (selectedRow?.type != row.type || selectedRow?.preset != row.preset)) {
                                selectedRow = row
                                if (row.customExtension == null && !row.isManualStage) {
                                    vm.previewModifierAddition(row.type, null, preset = row.preset)
                                }
                            }
                        }) { index ->
                        val row = activeRows[index]
                        val isSelected = if (row.customExtension != null || row.isManualStage) selectedRow === row else (dialog.type == row.type && dialog.preset == row.preset)
                        FloatingMenuRow(
                            label = row.label,
                            onClick = {
                                selectedRow = row
                                if (row.customExtension == null && !row.isManualStage) {
                                    vm.previewModifierAddition(row.type, null, preset = row.preset)
                                }
                            },
                            selected = isSelected,
                            bar = false,
                            enabled = !dialog.committing,
                            danger = row.conflict.severity == ModifierConflictSeverity.HARD,
                            warning = row.conflict.severity == ModifierConflictSeverity.SOFT,
                            trailing = if (row.count > 0) tr("modifier.add.existing", row.count) else null,
                        )
                    }
                }
            }
        }
        val detailColumn: @Composable () -> Unit = {
            val selectedCustom = selectedRow?.customExtension
            val isManualStage = selectedRow?.isManualStage == true
            if (activeType != null || selectedCustom != null || isManualStage) {
                val displayType = selectedCustom?.algorithm?.type ?: if (isManualStage) ModifierAuthorEdits.TYPE else activeType!!
                val activeTitle = selectedRow?.takeIf { it.type == displayType && it.preset == activePreset }?.label
                    ?: selectedCustom?.algorithm?.name
                    ?: modifierName(displayType)
                val activeDesc = selectedRow?.takeIf { it.type == displayType && it.preset == activePreset }?.description
                    ?: modifierDescription(displayType, activePreset)
                val activeConflict = selectedRow?.takeIf { it.type == displayType && it.preset == activePreset }?.conflict
                    ?: state.previewModel?.let { ModifierConflictAnalysis.additionConflict(it, dialog.targets, displayType, activePreset) }
                    ?: ModifierConflict.NONE
                Column(Modifier.width(228.dp).height(paneHeight)) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = activeTitle,
                            style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = when (activeConflict.severity) {
                                ModifierConflictSeverity.HARD -> colors.error
                                ModifierConflictSeverity.SOFT -> colors.warning
                                ModifierConflictSeverity.NONE -> colors.textPrimary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!activeDesc.isNullOrBlank()) {
                            Text(
                                text = activeDesc,
                                style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.5.sp),
                                color = colors.textMuted,
                            )
                        }
                        if (activeConflict.severity != ModifierConflictSeverity.NONE && activeConflict.messageKey != null) {
                            Text(
                                text = tr(activeConflict.messageKey),
                                style = typography.caption.copy(fontSize = 10.sp, lineHeight = 13.5.sp),
                                color = if (activeConflict.severity == ModifierConflictSeverity.HARD) colors.error else colors.warning,
                            )
                        }
                    }
                    FloatingMenuDivider()
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
                        if (dialog.loading) {
                            FloatingMenuSection(tr(if (dialog.committing) "modifier.adding" else "modifier.previewing"))
                        }
                        dialog.error?.let {
                            Text(
                                text = it,
                                style = typography.caption.copy(fontSize = 10.sp),
                                color = colors.warning,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        val planned = dialog.plan?.get("plan")?.jsonArray.orEmpty()
                        if (planned.isNotEmpty()) {
                            FloatingMenuSection(tr("modifier.details"))
                            planned.forEach { raw ->
                                val item = raw.jsonObject
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = modifierName(item.getValue("type").jsonPrimitive.content),
                                        style = typography.caption.copy(fontSize = 10.5.sp),
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = tr("modifier.plan.${item.getValue("disposition").jsonPrimitive.content}"),
                                        style = typography.caption.copy(fontSize = 9.5.sp),
                                        color = colors.textMuted,
                                        modifier = Modifier.padding(start = 6.dp),
                                    )
                                }
                            }
                            (dialog.type ?: planned.lastOrNull()?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull)?.let { previewType ->
                                Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)) {
                                    ModifierBehaviorPreview(previewType)
                                }
                            }
                        }
                    }
                    FloatingMenuDivider()
                    Box(Modifier.fillMaxWidth().padding(6.dp)) {
                        val customExt = selectedRow?.customExtension
                        val manualRow = selectedRow?.isManualStage == true
                        CompactButton(
                            text = tr("modifier.add"),
                            onClick = {
                                if (manualRow) {
                                    vm.addManualAdjustmentStage(onCreated = { newId ->
                                        vm.dismissModifierAddition()
                                        onManualStageCreated(newId)
                                    })
                                } else if (customExt != null) {
                                    vm.editModifier("modifier_add", buildJsonObject {
                                        put("type", customExt.algorithm.type)
                                        put("version", customExt.algorithm.version)
                                        put("config", customExt.algorithm.defaults)
                                        put("plugin", Json.encodeToJsonElement(ModifierPluginReference.serializer(), customExt.packageRef))
                                        putJsonArray("targets") {
                                            dialog.targets.forEach { t ->
                                                addJsonObject { put("kind", t.kind); put("id", t.id) }
                                            }
                                        }
                                    }) { failure ->
                                        if (failure == null) vm.dismissModifierAddition()
                                    }
                                } else {
                                    vm.confirmModifierAddition()
                                }
                            },
                            enabled = if (customExt != null || manualRow) !dialog.committing
                            else !dialog.loading && dialog.error == null && dialog.plan?.get("entries")?.jsonArray?.isNotEmpty() == true,
                            isPrimary = true,
                            height = 24.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Row(Modifier.height(IntrinsicSize.Min)) {
            if (opensLeft) {
                if (activeType != null || selectedRow?.customExtension != null || selectedRow?.isManualStage == true) {
                    detailColumn()
                    Box(Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
                }
                if (selectedCategory != null) {
                    itemColumn()
                    Box(Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
                }
                categoryColumn()
            } else {
                categoryColumn()
                if (selectedCategory != null) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
                    itemColumn()
                }
                if (activeType != null || selectedRow?.customExtension != null || selectedRow?.isManualStage == true) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(colors.divider))
                    detailColumn()
                }
            }
        }
    }
}
