/** Renders the modifier apply confirmation dialog and modifier addition cascading menu. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import io.github.psd2live.application.WorkspaceModifierPlan
import io.github.psd2live.core.PhysicsGenerator
import io.github.psd2live.core.modifier.BendAlgorithmPlugin
import io.github.psd2live.core.modifier.ModifierAuthorEdits
import io.github.psd2live.core.modifier.ModifierPartConfig
import io.github.psd2live.core.modifier.ModifierPluginAlgorithm
import io.github.psd2live.core.modifier.ModifierPluginReference
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.PluginDevArtifact
import io.github.psd2live.core.modifier.PluginDevArtifactStore
import io.github.psd2live.core.modifier.RigLegacyBindings
import io.github.psd2live.core.modifier.RigModifierAlgorithms
import io.github.psd2live.core.modifier.RigModifierInstance
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.core.modifier.RigSourceModifiers
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactFieldHint
import io.github.psd2live.ui.components.LocalMenuOpensLeft
import io.github.psd2live.ui.components.ModalPanel
import io.github.psd2live.ui.components.ModalTone
import io.github.psd2live.ui.components.Surface
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.ModifierConflict
import io.github.psd2live.ui.state.ModifierConflictAnalysis
import io.github.psd2live.ui.state.ModifierConflictSeverity
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.availability
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.tooloptions.GlidingColumn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class ModifierApplyRequest(val targetId: String, val all: Boolean = false)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ModifierApplyDialog(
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
        tryPrepareApplyPlan(stack, target.id, reports, scope = "prefix")
    }
    val canOfferFreezeOnly = !applyAll && index > 0 && target.id !in stack.appliedNodes && target.enabled
    val selectedPlan = remember(stack, target.id, reports, canOfferFreezeOnly) {
        if (!canOfferFreezeOnly) null
        else tryPrepareApplyPlan(stack, target.id, reports, scope = "selected")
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
                CompactFieldHint(tr("modifier.apply.fixedConflicts"), warning = true)
            }
            if (!canApplyPrefix) {
                CompactFieldHint(tr("modifier.apply.blocked"), warning = true)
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

@Composable
internal fun ModifierAdditionMenu(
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
                (preset.id == PhysicsGenerator.EYE_JELLY_ID) == (cat == "eye")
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
    PressMenu(
        expanded = true,
        press = Offset.Zero,
        onDismissRequest = { if (!dialog.committing) vm.dismissModifierAddition() },
        preferredMaxWidth = 540.dp,
    ) {
        val opensLeft = LocalMenuOpensLeft.current
        val categoryColumn: @Composable () -> Unit = {
            GlidingColumn(
                Modifier.width(108.dp).heightIn(max = paneHeight).verticalScroll(rememberScrollState()),
                categories.size,
                highlights = { !dialog.committing },
                onHover = { if (!dialog.committing) selectedCategory = categories[it] },
            ) { index ->
                val id = categories[index]
                FloatingMenuRow(
                    categoryName(id),
                    { selectedCategory = id },
                    selected = selectedCategory == id,
                    bar = false,
                    enabled = !dialog.committing,
                )
            }
        }
        val itemColumn: @Composable () -> Unit = {
            val cat = selectedCategory
            if (cat != null) {
                key(cat) {
                    GlidingColumn(
                        Modifier.width(188.dp).heightIn(max = paneHeight).verticalScroll(rememberScrollState()),
                        activeRows.size,
                        highlights = { !dialog.committing },
                        onHover = { index ->
                            val row = activeRows[index]
                            if (!dialog.committing && (selectedRow?.type != row.type || selectedRow?.preset != row.preset)) {
                                selectedRow = row
                                if (row.customExtension == null && !row.isManualStage) {
                                    vm.previewModifierAddition(row.type, null, preset = row.preset)
                                }
                            }
                        },
                    ) { index ->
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
