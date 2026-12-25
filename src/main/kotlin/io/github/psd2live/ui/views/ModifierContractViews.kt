package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.modifier.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private fun instanceDisplayLabel(stack: RigModifierStack, id: String): String {
    val inst = stack.instances.firstOrNull { it.id == id } ?: return id
    return inst.config["name"]?.jsonPrimitive?.contentOrNull ?: modifierName(inst.type)
}

@Composable
internal fun ModifierRolePill(roleWire: String) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val label = tr("modifier.role.$roleWire")
    val isHost = roleWire == ModifierRole.SCAFFOLD_AND_HOST.wire
    val isAddon = roleWire == ModifierRole.HOST_ADDON.wire
    val textColor = when {
        isHost -> colors.accent
        isAddon -> colors.textPrimary
        else -> colors.textMuted
    }
    val bgColor = when {
        isHost -> colors.accent.copy(alpha = 0.14f)
        isAddon -> colors.controlBackground
        else -> colors.panelElevated
    }
    val borderColor = when {
        isHost -> colors.accent.copy(alpha = 0.35f)
        else -> colors.border
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Corners.Control))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(Corners.Control))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    ) {
        Text(
            text = label,
            style = typography.caption.copy(fontSize = 9.5.sp),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun ModifierCapabilityStatusPill(state: ModifierCapabilityState, optional: Boolean) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val textColor = when (state) {
        ModifierCapabilityState.ACTIVE, ModifierCapabilityState.APPLIED -> colors.accent
        ModifierCapabilityState.DISABLED_UPSTREAM, ModifierCapabilityState.ORDERED_AFTER ->
            if (optional) colors.warning else colors.error
        ModifierCapabilityState.MISSING -> if (optional) colors.textMuted else colors.error
    }
    val bgColor = when (state) {
        ModifierCapabilityState.ACTIVE, ModifierCapabilityState.APPLIED -> colors.accent.copy(alpha = 0.12f)
        ModifierCapabilityState.DISABLED_UPSTREAM, ModifierCapabilityState.ORDERED_AFTER ->
            textColor.copy(alpha = 0.14f)
        ModifierCapabilityState.MISSING -> if (optional) colors.controlBackground else colors.error.copy(alpha = 0.14f)
    }
    val key = when (state) {
        ModifierCapabilityState.ACTIVE -> "modifier.contract.capState.active"
        ModifierCapabilityState.APPLIED -> "modifier.contract.capState.applied"
        ModifierCapabilityState.DISABLED_UPSTREAM -> "modifier.contract.capState.disabled"
        ModifierCapabilityState.ORDERED_AFTER -> "modifier.contract.capState.orderedAfter"
        ModifierCapabilityState.MISSING -> "modifier.contract.capState.missing"
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Corners.Control))
            .background(bgColor)
            .padding(horizontal = 4.dp, vertical = 1.dp),
    ) {
        Text(
            text = tr(key),
            style = typography.caption.copy(fontSize = 9.5.sp),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ModifierDiagnosticsCards(
    diagnostics: List<ModifierDiagnostic>,
    stack: RigModifierStack,
    enabled: Boolean,
    canRestorePlugin: Boolean = false,
    onApplyFix: (ModifierFixAction) -> Unit,
    onRestorePlugin: () -> Unit = {},
    onFreezeIr: () -> Unit = {},
    onSelectInstance: (String) -> Unit = {},
) {
    if (diagnostics.isEmpty()) return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
        for (diagnostic in diagnostics) {
            val isError = diagnostic.severity == ModifierDiagnosticSeverity.ERROR
            val toneColor = if (isError) colors.error else colors.warning
            val relatedNames = diagnostic.relatedIds.map { instanceDisplayLabel(stack, it) }.joinToString(", ")
            val capabilityNames = diagnostic.capabilities.map { cap ->
                if (cap == "rig.scaffold") tr("modifier.scaffold") else modifierName(cap)
            }.joinToString(", ")
            val summaryText = when (diagnostic.kind) {
                ModifierDiagnosticKind.DISABLED_UPSTREAM ->
                    tr("modifier.diagnostic.disabledUpstream", relatedNames.ifEmpty { capabilityNames })
                ModifierDiagnosticKind.INVERTED_ORDER ->
                    tr("modifier.diagnostic.invertedOrder", relatedNames.ifEmpty { capabilityNames })
                ModifierDiagnosticKind.STALE_PROVIDER_BINDING ->
                    tr("modifier.diagnostic.staleBinding", capabilityNames, relatedNames)
                ModifierDiagnosticKind.MISSING_DEPENDENCY ->
                    tr("modifier.diagnostic.missingDependency", capabilityNames)
                ModifierDiagnosticKind.ORPHANED_OVERRIDES ->
                    tr("modifier.diagnostic.orphanedOverrides", diagnostic.count)
                ModifierDiagnosticKind.CONFLICTING_OVERRIDES ->
                    tr("modifier.diagnostic.conflictingOverrides", diagnostic.count)
                ModifierDiagnosticKind.LEGACY_OVERRIDES ->
                    tr("modifier.diagnostic.legacyOverrides", diagnostic.count)
                ModifierDiagnosticKind.MISSING_PLUGIN ->
                    tr("modifier.diagnostic.missingPlugin", diagnostic.sanitizedDetail.orEmpty())
                ModifierDiagnosticKind.EVALUATION_FAILED ->
                    if (!diagnostic.sanitizedDetail.isNullOrBlank()) {
                        tr("modifier.diagnostic.evaluationFailedDetail", diagnostic.sanitizedDetail)
                    } else {
                        tr("modifier.diagnostic.evaluationFailed")
                    }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Corners.Control))
                    .background(toneColor.copy(alpha = 0.10f))
                    .border(1.dp, toneColor.copy(alpha = 0.32f), RoundedCornerShape(Corners.Control))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = summaryText,
                    style = typography.caption,
                    color = toneColor,
                )
                val hasPluginActions = diagnostic.kind == ModifierDiagnosticKind.MISSING_PLUGIN
                if (diagnostic.fixes.isNotEmpty() || hasPluginActions || diagnostic.relatedIds.size == 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for ((idx, fix) in diagnostic.fixes.withIndex()) {
                            val fixLabel = when (fix) {
                                is ModifierFixAction.EnableUpstream ->
                                    if (fix.moveInstanceId != null) tr("modifier.fix.enableAndReorder")
                                    else tr("modifier.fix.enableUpstream")
                                is ModifierFixAction.MoveAfterDependencies -> tr("modifier.fix.moveAfterDependencies")
                                is ModifierFixAction.RebindProviders -> tr("modifier.fix.rebindProviders")
                                is ModifierFixAction.PruneOrphanedOverrides -> tr("modifier.fix.pruneOrphaned", fix.orphanedCount)
                                is ModifierFixAction.ExtractManualOverrides -> tr("modifier.fix.extractOverrides")
                                is ModifierFixAction.RetryEvaluation -> tr("modifier.fix.retryEvaluation")
                            }
                            CompactButton(
                                text = fixLabel,
                                onClick = { onApplyFix(fix) },
                                enabled = enabled,
                                isPrimary = idx == 0,
                                height = 22.dp,
                            )
                        }
                        if (hasPluginActions) {
                            if (canRestorePlugin) {
                                CompactButton(
                                    text = tr("modifier.recovery.restoreCurrent"),
                                    onClick = onRestorePlugin,
                                    enabled = enabled,
                                    isPrimary = true,
                                    height = 22.dp,
                                )
                            }
                            CompactButton(
                                text = tr("modifier.recovery.freezeIr"),
                                onClick = onFreezeIr,
                                enabled = enabled,
                                height = 22.dp,
                            )
                        } else if (diagnostic.relatedIds.size == 1 && diagnostic.fixes.isEmpty()) {
                            val targetId = diagnostic.relatedIds.single()
                            CompactButton(
                                text = tr("modifier.contract.jumpToProvider", instanceDisplayLabel(stack, targetId)),
                                onClick = { onSelectInstance(targetId) },
                                height = 22.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModifierWhiteBoxContractTab(
    selected: RigModifierInstance,
    contract: ModifierContractSnapshot?,
    stack: RigModifierStack,
    report: JsonObject?,
    state: PSD2LiveState,
    contentNames: ModifierContentNameIndex,
    enabled: Boolean,
    canRestorePlugin: Boolean,
    vm: PSD2LiveViewModel,
    onSelectInstance: (String) -> Unit,
    onOpenTargetsTab: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    if (contract == null) return

    // 1. Inputs Contract
    val inputItemCount = contract.inputs.requiredCapabilities.size +
        contract.inputs.activeOptionalCapabilities.size +
        contract.inputs.inputParameters.size
    RememberedModifierSection(
        stateKey = "${selected.id}:contract:inputs",
        title = tr("modifier.contract.inputs"),
        defaultExpanded = true,
        summary = if (inputItemCount > 0) tr("modifier.count", inputItemCount) else "",
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = tr("modifier.contract.roleLabel"),
                style = typography.caption,
                color = colors.textMuted,
            )
            ModifierRolePill(contract.role.wire)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = tr("modifier.contract.targetsSummary", contract.inputs.targets.size),
                style = typography.caption,
                color = colors.textPrimary,
            )
            if (contract.inputs.targets.isNotEmpty()) {
                CompactButton(
                    text = tr("modifier.targetList"),
                    onClick = onOpenTargetsTab,
                    height = 20.dp,
                )
            }
        }
        if (contract.inputs.usesLandmarks) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = tr("modifier.contract.landmarks"),
                    style = typography.caption,
                    color = colors.textMuted,
                )
                Text(
                    text = tr("modifier.contract.landmarks.used"),
                    style = typography.caption.copy(fontWeight = FontWeight.Medium),
                    color = colors.accent,
                )
            }
        }
        val capabilities = contract.inputs.requiredCapabilities + contract.inputs.activeOptionalCapabilities
        if (capabilities.isNotEmpty()) {
            Divider(color = colors.divider, thickness = 1.dp)
            Text(
                text = tr("modifier.contract.upstreamCapabilities"),
                style = typography.caption.copy(fontWeight = FontWeight.Medium),
                color = colors.textMuted,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (cap in capabilities) {
                    val capTitle = if (cap.capability == "rig.scaffold") tr("modifier.scaffold") else modifierName(cap.capability)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                    ) {
                        Text(
                            text = if (cap.optional) tr("modifier.contract.optionalCap", capTitle) else capTitle,
                            style = typography.caption,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (cap.providerId != null && stack.instances.any { it.id == cap.providerId }) {
                            val providerName = instanceDisplayLabel(stack, cap.providerId)
                            Text(
                                text = providerName,
                                style = typography.caption,
                                color = colors.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .handCursor()
                                    .clickable(
                                        interactionSource = remember(cap.providerId) { MutableInteractionSource() },
                                        indication = null,
                                    ) { onSelectInstance(cap.providerId) },
                            )
                        }
                        ModifierCapabilityStatusPill(cap.state, cap.optional)
                    }
                }
            }
            ModifierDependencies(selected, stack, enabled, vm)
        }
        if (contract.inputs.inputParameters.isNotEmpty()) {
            Divider(color = colors.divider, thickness = 1.dp)
            Text(
                text = tr("modifier.contract.inputParameters"),
                style = typography.caption.copy(fontWeight = FontWeight.Medium),
                color = colors.textMuted,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (param in contract.inputs.inputParameters) {
                    val paramLabel = contentNames.nameOf("parameter", param.parameterId)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                    ) {
                        Text(
                            text = paramLabel,
                            style = typography.caption,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .handCursor()
                                .clickable(
                                    interactionSource = remember(param.parameterId) { MutableInteractionSource() },
                                    indication = null,
                                ) { vm.locateModifierContent("parameter", param.parameterId) },
                        )
                        val pid = param.providerId
                        if (pid != null && stack.instances.any { it.id == pid }) {
                            Text(
                                text = instanceDisplayLabel(stack, pid),
                                style = typography.caption,
                                color = colors.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .handCursor()
                                    .clickable(
                                        interactionSource = remember(pid) { MutableInteractionSource() },
                                        indication = null,
                                    ) { onSelectInstance(pid) },
                            )
                        } else {
                            Text(
                                text = tr("modifier.contract.baseSource"),
                                style = typography.caption,
                                color = colors.textMuted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        if (contract.relations.downstreamConsumers.isNotEmpty()) {
            Divider(color = colors.divider, thickness = 1.dp)
            Text(
                text = tr("modifier.contract.downstreamConsumers"),
                style = typography.caption.copy(fontWeight = FontWeight.Medium),
                color = colors.textMuted,
            )
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (consumerId in contract.relations.downstreamConsumers) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Corners.Control))
                            .background(colors.controlBackground.copy(alpha = 0.6f))
                            .handCursor()
                            .clickable(
                                interactionSource = remember(consumerId) { MutableInteractionSource() },
                                indication = null,
                            ) { onSelectInstance(consumerId) }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                    ) {
                        Text(
                            text = instanceDisplayLabel(stack, consumerId),
                            style = typography.caption,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconFlowDirection(
                            upstream = false,
                            modifier = Modifier.size(10.dp),
                            tint = colors.textMuted,
                        )
                    }
                }
            }
        }
    }

    // 2. Outputs Contract
    val out = contract.outputs
    RememberedModifierSection(
        stateKey = "${selected.id}:contract:outputs",
        title = tr("modifier.contract.outputs"),
        defaultExpanded = true,
        summary = tr("modifier.count", out.totalContributions),
    ) {
        val summaryParts = buildList {
            if (out.parameters.isNotEmpty()) add("${tr("modifier.contract.outKind.parameter")} ${out.parameters.size}")
            if (out.deformers.isNotEmpty()) add("${tr("modifier.contract.outKind.deformer")} ${out.deformers.size}")
            if (out.meshes.isNotEmpty()) add("${tr("modifier.contract.outKind.mesh")} ${out.meshes.size}")
            if (out.parts.isNotEmpty()) add("${tr("modifier.contract.outKind.part")} ${out.parts.size}")
            if (out.physicsGroups.isNotEmpty()) add("${tr("modifier.contract.outKind.physics")} ${out.physicsGroups.size}")
            if (out.motionClips.isNotEmpty()) add("${tr("modifier.contract.outKind.motion")} ${out.motionClips.size}")
            if (out.ownedKeyformsCount > 0) add(tr("modifier.contract.ownedKeyformsCount", out.ownedKeyformsCount))
        }
        if (summaryParts.isNotEmpty()) {
            Text(
                text = summaryParts.joinToString(" · "),
                style = typography.caption,
                color = colors.textMuted,
            )
        } else {
            Text(
                text = tr("modifier.contract.outputsEmpty"),
                style = typography.caption,
                color = colors.textMuted,
            )
        }
        ModifierBehaviorPreview(selected.type, selected.version)
    }
    report?.let { ModifierContributions(it, state, vm) }

    // 3. Diagnostics Contract
    RememberedModifierSection(
        stateKey = "${selected.id}:contract:diagnostics",
        title = tr("modifier.contract.diagnostics"),
        defaultExpanded = true,
        summary = if (contract.diagnostics.isEmpty()) tr("modifier.contract.diagnostics.okBadge")
        else tr("modifier.count", contract.diagnostics.size),
    ) {
        if (contract.diagnostics.isEmpty()) {
            Text(
                text = tr("modifier.contract.diagnostics.healthy"),
                style = typography.caption,
                color = colors.textMuted,
            )
        } else {
            ModifierDiagnosticsCards(
                diagnostics = contract.diagnostics,
                stack = stack,
                enabled = enabled,
                canRestorePlugin = canRestorePlugin,
                onApplyFix = { fix -> vm.applyModifierFix(fix, stack) },
                onRestorePlugin = { vm.upgradeModifier(selected.id) },
                onFreezeIr = { vm.freezeEvaluatedIr() },
                onSelectInstance = onSelectInstance,
            )
        }
    }
}
