/** Model presets section with live slider drafts and legacy conversion preview banner. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.MouthLipLayer
import io.github.psd2live.core.MouthLipLayers
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.ColorPickerSwatch
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.LiveFloatDraft
import io.github.psd2live.ui.components.MouthSettingsPopupButton
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.LegacyConversionPreview
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

@Composable
internal fun ModelPresetsSection(
    state: PSD2LiveState,
    viewModel: PSD2LiveViewModel,
) {
    if (state.rigEdits.modifierStack != null) {
        ModifierStackPanel(state, viewModel)
        return
    }
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val isBusy = state.isAnalyzing || state.isGenerating || state.workspaceEditBusy || state.editorDraftBusy

    fun expandAll(expanded: Boolean) {
        viewModel.setStrengthSubExpanded(expanded)
        viewModel.setRigModulesExpanded(expanded)
        viewModel.setDynamicsSubExpanded(expanded)
        viewModel.setSimulationPresetsExpanded(expanded)
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Open or close every group, and reset every preset.
        val migrationPreview = viewModel.legacyConversionPreview
            ?.takeIf { it.matches(state.projectId, state.projectOpenGeneration, state.historySnapshot?.headNodeId) }
        LaunchedEffect(state.projectId, state.projectOpenGeneration, state.historySnapshot?.headNodeId) {
            viewModel.dismissLegacyConversionPreviewIfStale(state.projectId, state.projectOpenGeneration, state.historySnapshot?.headNodeId)
        }
        PanelToolbar {
            CompactButton(
                tr("modifier.convert"),
                { viewModel.requestLegacyConversion("stack") },
                enabled = !isBusy && state.previewModel != null && migrationPreview?.loading != true,
                height = 22.dp,
            )
            CompactButton(
                tr("modifier.freeze"),
                { viewModel.requestLegacyConversion("bake") },
                enabled = !isBusy && state.previewModel != null && migrationPreview?.loading != true,
                height = 22.dp,
            )
            CompactButton(
                tr("modifier.upgradeModern"),
                {
                    viewModel.dismissLegacyConversionPreview()
                    viewModel.editModifier(
                        "modifier_switch",
                        buildJsonObject { put("group", JsonPrimitive("modern")) },
                    )
                },
                enabled = !isBusy && state.previewModel != null && migrationPreview?.loading != true,
                height = 22.dp,
            )
            Spacer(Modifier.weight(1f))
            PanelExpandCollapseButtons(onExpandAll = { expandAll(true) }, onCollapseAll = { expandAll(false) }, enabled = !state.meshOnly)
            PanelResetButton(onClick = { viewModel.resetModelPresetsToDefault() }, enabled = !isBusy, tooltip = tr("settings.resetHint"))
        }
        if (migrationPreview != null) {
            LegacyConversionPreviewBanner(migrationPreview, viewModel, enabled = !isBusy)
        }

        val mouthSummary = if (state.mouthOutlineEnabled) " · ${tr("mouth.outline")}" else ""
        PresetFolderRow(
            title = tr("settings.group.rigging"),
            summary = if (state.meshOnly) tr("export.disabled")
            else tr(
                "inspector.riggingStrengthSummary",
                "%.2f".format(state.headStrength),
                "%.2f".format(state.bodyStrength),
            ) + mouthSummary,
            expanded = state.strengthSubExpanded,
            enabled = !isBusy && !state.meshOnly,
        ) { viewModel.setStrengthSubExpanded(!state.strengthSubExpanded) }

        if (state.strengthSubExpanded && !state.meshOnly) {
            val windowGpu = rememberWindowGpu()
            val composited = windowGpu != null && windowGpu.composited.value
            val headDraft = remember { LiveFloatDraft(state.headStrength) }
            val bodyDraft = remember { LiveFloatDraft(state.bodyStrength) }
            val mouthThicknessDraft = remember { LiveFloatDraft(state.mouthThickness) }
            val seeThroughDraft = remember { LiveFloatDraft(state.seeThroughOpacity) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 8.dp, top = 2.dp, bottom = 3.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                CompactCheckbox(
                    checked = state.featureDisplacementEnabled,
                    onCheckedChange = viewModel::setFeatureDisplacementEnabled,
                    label = tr("model.deformer.featureDisplacement"),
                    enabled = !isBusy && !state.meshOnly,
                )

                LiveSliderSpinnerRow(
                    label = tr("settings.headStrength"),
                    value = state.headStrength,
                    draft = headDraft,
                    composited = composited,
                    onRequestRedraw = { windowGpu?.requestRedraw() },
                    fieldKey = "setHeadStrength",
                    valueRange = 0.0f..4.0f,
                    step = 0.05,
                    decimals = 2,
                    unit = tr("settings.unit.x"),
                    enabled = !isBusy,
                    onCommit = viewModel::setHeadStrength,
                    viewModel = viewModel,
                )

                LiveSliderSpinnerRow(
                    label = tr("settings.bodyStrength"),
                    value = state.bodyStrength,
                    draft = bodyDraft,
                    composited = composited,
                    onRequestRedraw = { windowGpu?.requestRedraw() },
                    fieldKey = "setBodyStrength",
                    valueRange = 0.0f..4.0f,
                    step = 0.05,
                    decimals = 2,
                    unit = tr("settings.unit.x"),
                    enabled = !isBusy,
                    onCommit = viewModel::setBodyStrength,
                    viewModel = viewModel,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactCheckbox(
                        checked = state.mouthOutlineEnabled,
                        onCheckedChange = { viewModel.setMouthOutlineEnabled(it) },
                        label = tr("mouth.outline"),
                        enabled = !isBusy && !state.meshOnly,
                        modifier = Modifier.weight(1f),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        MouthSettingsPopupButton(
                            state = state,
                            enabled = !isBusy && !state.meshOnly,
                            onApply = viewModel::setMouthShapeCurve,
                        )
                    }
                }

                if (state.mouthOutlineEnabled) {
                    LiveSliderSpinnerRow(
                        label = tr("mouth.thickness"),
                        value = state.mouthThickness,
                        draft = mouthThicknessDraft,
                        composited = composited,
                        onRequestRedraw = { windowGpu?.requestRedraw() },
                        fieldKey = "setMouthThickness",
                        valueRange = 0.5f..8.0f,
                        step = 0.1,
                        decimals = 1,
                        unit = "px",
                        enabled = !isBusy && !state.meshOnly,
                        onCommit = viewModel::setMouthThickness,
                        viewModel = viewModel,
                    )

                    val sampledColor = remember(state.analysis, state.alphaThreshold) {
                        state.analysis?.layers?.firstOrNull {
                            it.source !is MouthLipLayer &&
                                it.semantic.tag in setOf(SemanticTag.MOUTH, SemanticTag.MOUTH_OPEN) &&
                                it.opaquePixels > 0
                        }?.let { MouthLipLayers.perimeterColor(it.source.raster, state.alphaThreshold) } ?: 0x482C32
                    }
                    val autoColor = state.mouthColor == null
                    val rgb = state.mouthColor ?: sampledColor

                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactCheckbox(
                            checked = autoColor,
                            onCheckedChange = { auto ->
                                viewModel.setMouthColor(if (auto) null else (state.mouthColor ?: sampledColor))
                            },
                            label = tr("mouth.autoColor"),
                            enabled = !isBusy && !state.meshOnly,
                            modifier = Modifier.weight(1f),
                        )
                        ColorPickerSwatch(
                            onEditStart = { viewModel.beginEditorField("mouthColor") },
                            onEditEnd = { viewModel.endEditorField("mouthColor") },
                            color = rgb,
                            enabled = !isBusy && !state.meshOnly,
                            onColorChanged = { chosenRgb ->
                                viewModel.setMouthColor(chosenRgb)
                            },
                            sampledColor = sampledColor,
                            commitOnRelease = true,
                        )
                        var hexInput by remember(state.mouthColor, autoColor) {
                            mutableStateOf("%06X".format(state.mouthColor ?: sampledColor))
                        }
                        CompactTextField(
                            value = if (autoColor) "%06X".format(sampledColor) else hexInput,
                            onValueChange = { newHex ->
                                hexInput = newHex
                                val cleaned = newHex.trim().removePrefix("#")
                                if (cleaned.length == 6) {
                                    cleaned.toIntOrNull(16)?.let { c ->
                                        viewModel.setMouthColor(c)
                                    }
                                }
                            },
                            enabled = !isBusy && !state.meshOnly && !autoColor,
                            isMono = true,
                            placeholder = "#RRGGBB",
                            modifier = Modifier.width(68.dp),
                            height = 20.dp,
                        )
                    }
                }

                // Features shown through the bangs: copies over the front hair, clipped to it.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactCheckbox(
                        checked = state.seeThroughBrows,
                        onCheckedChange = { viewModel.setSeeThroughBrows(it) },
                        label = tr("seeThrough.brows"),
                        enabled = !isBusy && !state.meshOnly,
                        modifier = Modifier.weight(1f),
                    )
                    CompactCheckbox(
                        checked = state.seeThroughEyes,
                        onCheckedChange = { viewModel.setSeeThroughEyes(it) },
                        label = tr("seeThrough.eyes"),
                        enabled = !isBusy && !state.meshOnly,
                        modifier = Modifier.weight(1f),
                    )
                }

                if (state.seeThroughBrows || state.seeThroughEyes) {
                    LiveSliderSpinnerRow(
                        label = tr("seeThrough.opacity"),
                        value = state.seeThroughOpacity,
                        draft = seeThroughDraft,
                        composited = composited,
                        onRequestRedraw = { windowGpu?.requestRedraw() },
                        fieldKey = "setSeeThroughOpacity",
                        valueRange = 0f..1f,
                        spinnerScale = 100.0,
                        step = 5.0,
                        decimals = 0,
                        unit = "%",
                        enabled = !isBusy && !state.meshOnly,
                        onCommit = viewModel::setSeeThroughOpacity,
                        viewModel = viewModel,
                    )
                }
            }
        }

        RigModulePresets(state, viewModel, isBusy)

        // Which generated motions the model has, by group; the animation panel lists, tunes and switches each one.
        val motionGroups = listOfNotNull(
            tr("settings.motion.basic").takeIf { state.motionBasic },
            tr("settings.motion.skeleton").takeIf { state.motionSkeleton },
        )
        PresetFolderRow(
            title = tr("settings.group.motions"),
            summary = when {
                state.meshOnly -> tr("export.disabled")
                motionGroups.isEmpty() -> tr("settings.motion.none")
                else -> motionGroups.joinToString(" · ")
            },
            expanded = state.dynamicsSubExpanded,
            enabled = !isBusy && !state.meshOnly,
        ) { viewModel.setDynamicsSubExpanded(!state.dynamicsSubExpanded) }

        if (state.dynamicsSubExpanded && !state.meshOnly) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 8.dp, top = 2.dp, bottom = 3.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CompactCheckbox(
                        checked = state.motionBasic,
                        onCheckedChange = viewModel::setMotionBasic,
                        label = tr("settings.motion.basic"),
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                    CompactCheckbox(
                        checked = state.motionSkeleton,
                        onCheckedChange = viewModel::setMotionSkeleton,
                        label = tr("settings.motion.skeleton"),
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = tr("settings.motion.hint"),
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textMuted,
                )
            }
        }

        SimulationPresetsGroup(state, viewModel)
    }
}

/** Shared labeled row pairing a live-draft [CompactSlider] with a synchronized [CompactNumberSpinner]. */
@Composable
private fun LiveSliderSpinnerRow(
    label: String,
    value: Float,
    draft: LiveFloatDraft,
    composited: Boolean,
    onRequestRedraw: () -> Unit,
    fieldKey: String,
    valueRange: ClosedFloatingPointRange<Float>,
    step: Double,
    decimals: Int,
    unit: String,
    enabled: Boolean,
    onCommit: (Float) -> Unit,
    viewModel: PSD2LiveViewModel,
    spinnerScale: Double = 1.0,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = typography.body.copy(fontSize = 10.5.sp),
            color = colors.textPrimary,
            modifier = Modifier.width(76.dp),
            textAlign = TextAlign.Right,
        )
        Spacer(Modifier.width(5.dp))
        CompactSlider(
            value = value,
            onValueChange = {},
            onValueChangeStarted = {
                draft.begin(value, composited)
                viewModel.beginEditorGesture()
            },
            onValueChangeFinished = viewModel::endEditorGesture,
            valueRange = valueRange,
            enabled = enabled,
            height = 14.dp,
            modifier = Modifier.weight(1f),
            liveValue = { draft.currentOr(value) },
            liveBackground = colors.panelBackground,
            onLiveValueChange = {
                draft.update(it, composited)
                onRequestRedraw()
            },
            onLiveValueCommit = {
                onCommit(draft.end(composited))
            },
        )
        Spacer(Modifier.width(4.dp))
        @Suppress("UNUSED_EXPRESSION")
        draft.fallbackVersion
        CompactNumberSpinner(
            onEditStart = { viewModel.beginEditorField(fieldKey) },
            onEditEnd = { viewModel.endEditorField(fieldKey) },
            value = draft.currentOr(value).toDouble() * spinnerScale,
            onValueChange = { onCommit((it / spinnerScale).toFloat()) },
            min = valueRange.start.toDouble() * spinnerScale,
            max = valueRange.endInclusive.toDouble() * spinnerScale,
            step = step,
            decimals = decimals,
            unit = unit,
            enabled = enabled,
            modifier = Modifier.width(60.dp),
            height = 20.dp,
            liveValue = { draft.currentOr(value).toDouble() * spinnerScale },
        )
    }
}

@Composable
private fun LegacyConversionPreviewBanner(
    preview: LegacyConversionPreview,
    viewModel: PSD2LiveViewModel,
    enabled: Boolean,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val shape = RoundedCornerShape(Corners.Control)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.Margin, vertical = Spacing.Gap)
            .background(colors.panelElevated, shape)
            .border(1.dp, colors.border, shape)
            .padding(Spacing.Margin),
        verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
    ) {
        when {
            preview.loading -> {
                Text(
                    text = tr("modifier.convert.preview.loading"),
                    style = typography.caption,
                    color = colors.textMuted,
                )
            }
            preview.error != null -> {
                InspectorHint(preview.error, warning = true)
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    CompactButton(tr("modifier.freeze"), { viewModel.requestLegacyConversion("bake") }, enabled = enabled, height = 22.dp)
                    CompactButton(tr("action.cancel"), { viewModel.dismissLegacyConversionPreview() }, enabled = enabled, height = 22.dp)
                }
            }
            else -> {
                Text(
                    text = tr("modifier.convert.preview.diffTitle", preview.fields.joinToString(", ")),
                    style = typography.caption,
                    color = colors.warning,
                )
                if (preview.objects.isNotEmpty()) {
                    val summary = preview.objects.entries.joinToString("; ") { (kind, detail) ->
                        val obj = detail as? JsonObject
                        val added = (obj?.get("added") as? JsonObject)?.get("count")?.let { (it as? JsonPrimitive)?.content } ?: "0"
                        val removed = (obj?.get("removed") as? JsonObject)?.get("count")?.let { (it as? JsonPrimitive)?.content } ?: "0"
                        val changed = (obj?.get("changed") as? JsonObject)?.get("count")?.let { (it as? JsonPrimitive)?.content } ?: "0"
                        val order = (obj?.get("order_changed") as? JsonPrimitive)?.content == "true"
                        val parts = buildList {
                            if (added != "0") add("+$added")
                            if (removed != "0") add("-$removed")
                            if (changed != "0") add("~$changed")
                            if (order) add("order")
                        }
                        if (parts.isEmpty()) kind else "$kind(${parts.joinToString(",")})"
                    }
                    Text(
                        text = summary,
                        style = typography.caption,
                        color = colors.textMuted,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                    CompactButton(
                        text = tr("modifier.convert.preview.accept"),
                        onClick = { viewModel.commitLegacyConversion(preview.mode, acceptDifferences = true) },
                        enabled = enabled,
                        height = 22.dp,
                    )
                    if (preview.mode != "bake") {
                        CompactButton(
                            text = tr("modifier.convert.preview.useFreeze"),
                            onClick = { viewModel.requestLegacyConversion("bake") },
                            enabled = enabled,
                            height = 22.dp,
                        )
                    }
                    CompactButton(
                        text = tr("action.cancel"),
                        onClick = { viewModel.dismissLegacyConversionPreview() },
                        enabled = enabled,
                        height = 22.dp,
                    )
                }
            }
        }
    }
}
