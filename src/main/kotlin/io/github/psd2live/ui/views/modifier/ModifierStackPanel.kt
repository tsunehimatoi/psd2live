/** Renders the modifier stack panel, toolbar, stage cursor footer, and shared naming helpers. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.WorkspaceModifierPlan
import io.github.psd2live.application.WorkspaceModifierUpgrade
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.modifier.BendAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierApplyPlan
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierContractAnalysis
import io.github.psd2live.core.modifier.ModifierDiagnosticKind
import io.github.psd2live.core.modifier.ModifierPluginCatalog
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierStackRelations
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSourceModifiers
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactTabBar
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconAdd
import io.github.psd2live.ui.components.IconCheck
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconFolder
import io.github.psd2live.ui.components.IconPipelineTerminal
import io.github.psd2live.ui.components.IconStageCursor
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.ModifierOrderHierarchy
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRadio
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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

internal fun modifierDescription(type: String, preset: String? = null): String? = when {
    type == "simulation" && preset in setOf("front_hair", "back_hair") -> tr("modifier.simulation.$preset.hint")
    type == "simulation" && preset == "clothing" -> tr("modifier.clothing.simulation.hint")
    type == "physics" && preset == PhysicsGenerator.EYE_JELLY_ID -> tr("settings.rig.module.eye.jelly.hint")
    type == "physics" && preset == PhysicsGenerator.FRONT_HAIR_ID -> tr("model.physics.frontHair.hint")
    type == "physics" && preset == PhysicsGenerator.BACK_HAIR_ID -> tr("model.physics.backHair.hint")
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

internal class ModifierContentNameIndex(puppet: PuppetModel?) {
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

internal fun tryPrepareApplyPlan(
    stack: RigModifierStack,
    targetId: String,
    reports: Map<String, JsonObject>,
    scope: String,
): JsonObject? = try {
    ModifierApplyPlan.prepare(stack, targetId, reports, scope = scope)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

@OptIn(ExperimentalFoundationApi::class)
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
        val plan = tryPrepareApplyPlan(stack, targetId, reports, scope = "prefix")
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
                                        .background(if (footerHovered && enabled) colors.controlHover else Color.Transparent)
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
                                                                            .heightIn(min = 24.dp)
                                                                            .glideItem(enabled = true, spanWidth = true)
                                                                            .handCursor()
                                                                            .clickable(
                                                                                interactionSource = remember { MutableInteractionSource() },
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
