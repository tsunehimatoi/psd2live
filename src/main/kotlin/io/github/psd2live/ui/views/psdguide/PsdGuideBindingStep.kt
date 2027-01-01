/**
 * Binding step entrypoints for the PSD guide: shared classification labels, filter tabs,
 * search bar, and pinned inspector coordinator.
 */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.LayerTags
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.IconSearch
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.GlidingSegments

internal enum class BindingFilterTab { TODO, AUTO, ALL }

/** Panel width below which a finding shows one thumbnail, so that its title stays readable. */
private val CompactFindingWidth = 360.dp

internal fun partLabel(tag: SemanticTag): String =
    LayerTags.parts[tag]?.joinToString(" · ") { tagLabel(it) } ?: tr("psdGuide.binding.unclassified")

internal fun sideLabel(side: Side): String = when (side) {
    Side.LEFT -> tagLabel(LayerTags.LEFT)
    Side.RIGHT -> tagLabel(LayerTags.RIGHT)
    Side.NONE -> tr("psdGuide.binding.noSide")
}

internal fun effectiveClassification(
    report: PsdGuideBindings.Result,
    layer: ClassifiedLayer,
): LayerClassificationOverride = report.overrides[layer.source.id.raw] ?: PsdGuideBindings.classification(layer)

/**
 * Right-hand inspector sidebar for the Binding step: segmented filter tabs (Review / Auto-fixed /
 * All Layers), search box, scrollable DCC layer list, and pinned classification editor.
 */
@Composable
internal fun BindingGuideControls(state: PsdGuideState) {
    val report = state.bindings ?: return
    val colors = LocalToolColors.current
    val layersById = remember(report) { report.layers.associateBy { it.source.id.raw } }

    val availableTabs = remember(report.automatic.isNotEmpty()) {
        buildList {
            add(BindingFilterTab.TODO)
            if (report.automatic.isNotEmpty()) add(BindingFilterTab.AUTO)
            add(BindingFilterTab.ALL)
        }
    }
    var selectedTab by remember(state.source) {
        mutableStateOf(
            when {
                report.findings.isNotEmpty() -> BindingFilterTab.TODO
                report.automatic.isNotEmpty() -> BindingFilterTab.AUTO
                else -> BindingFilterTab.ALL
            },
        )
    }
    val effectiveTab = if (selectedTab in availableTabs) selectedTab else availableTabs.first()
    LaunchedEffect(availableTabs, selectedTab) {
        if (selectedTab !in availableTabs) selectedTab = availableTabs.first()
    }

    var query by remember(state.source) { mutableStateOf("") }
    var missingPromptTag by remember(state.source) { mutableStateOf<SemanticTag?>(null) }

    val activeMissingPrompt = missingPromptTag?.takeIf { tag ->
        effectiveTab == BindingFilterTab.ALL &&
            report.findings.any { it.kind == PsdGuideBindings.Kind.MISSING && it.tag == tag }
    }
    LaunchedEffect(report, effectiveTab) {
        if (missingPromptTag != null && (effectiveTab != BindingFilterTab.ALL ||
                report.findings.none { it.kind == PsdGuideBindings.Kind.MISSING && it.tag == missingPromptTag })
        ) {
            missingPromptTag = null
        }
    }

    val activeCount = when (effectiveTab) {
        BindingFilterTab.TODO -> report.findings.size
        BindingFilterTab.AUTO -> report.automatic.size
        BindingFilterTab.ALL -> report.layers.size
    }
    val showSearch = effectiveTab == BindingFilterTab.ALL || activeCount > 8 || query.isNotBlank()
    val trimmedQuery = query.trim()

    val filteredFindings = remember(report.findings, layersById, trimmedQuery) {
        if (trimmedQuery.isEmpty()) report.findings
        else report.findings.filter { finding ->
            val kindLabel = tr("psdGuide.binding.kind.${finding.kind.name.lowercase()}")
            val tagText = partLabel(finding.tag)
            kindLabel.contains(trimmedQuery, ignoreCase = true) ||
                tagText.contains(trimmedQuery, ignoreCase = true) ||
                finding.layers.any { id ->
                    val layer = layersById[id] ?: return@any false
                    layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                        layer.source.groupPath.contains(trimmedQuery, ignoreCase = true)
                }
        }
    }
    val autoEntries = remember(report.automatic, layersById, trimmedQuery) {
        val entries = report.automatic.entries.mapNotNull { (id, value) ->
            val layer = layersById[id] ?: return@mapNotNull null
            Triple(id, value, layer)
        }
        if (trimmedQuery.isEmpty()) entries
        else entries.filter { (_, value, layer) ->
            layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                layer.source.groupPath.contains(trimmedQuery, ignoreCase = true) ||
                partLabel(value.tag).contains(trimmedQuery, ignoreCase = true) ||
                sideLabel(value.side).contains(trimmedQuery, ignoreCase = true)
        }
    }
    val filteredLayers = remember(report, trimmedQuery) {
        if (trimmedQuery.isEmpty()) report.layers
        else report.layers.filter { layer ->
            val value = effectiveClassification(report, layer)
            layer.source.name.contains(trimmedQuery, ignoreCase = true) ||
                layer.source.groupPath.contains(trimmedQuery, ignoreCase = true) ||
                partLabel(value.tag).contains(trimmedQuery, ignoreCase = true) ||
                sideLabel(value.side).contains(trimmedQuery, ignoreCase = true)
        }
    }

    val navigableFocuses = remember(effectiveTab, filteredFindings, autoEntries, filteredLayers) {
        when (effectiveTab) {
            BindingFilterTab.TODO -> filteredFindings.mapNotNull { it.layers.takeIf { ids -> ids.isNotEmpty() } }
            BindingFilterTab.AUTO -> autoEntries.map { listOf(it.first) }
            BindingFilterTab.ALL -> filteredLayers.map { listOf(it.source.id.raw) }
        }
    }
    val currentNavIndex = navigableFocuses.indexOfFirst { it == state.bindingFocus }

    val focusedLayers = remember(state.bindingFocus, layersById) {
        state.bindingFocus.mapNotNull(layersById::get).distinctBy { it.source.id.raw }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val boundedHeight = constraints.hasBoundedHeight
        val rootModifier = if (boundedHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth()
        val findingThumbnails = if (maxWidth < CompactFindingWidth) 1 else 3
        val inspectorMaxHeight = if (boundedHeight) maxOf(128.dp, maxHeight * 0.44f) else Dp.Unspecified

        Column(
            modifier = rootModifier,
            verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            val listModifier = if (boundedHeight) {
                Modifier.weight(1f).fillMaxWidth()
            } else {
                Modifier.fillMaxWidth().heightIn(max = 220.dp)
            }
            GuideNote(tr("psdGuide.step.binding.desc"))

            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.Gap)) {
                Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    GlidingSegments(
                        choices = availableTabs,
                        selected = effectiveTab,
                        onSelect = { tab ->
                            selectedTab = tab
                            if (tab != BindingFilterTab.ALL) missingPromptTag = null
                        },
                        label = { tab ->
                            when (tab) {
                                BindingFilterTab.TODO -> tr("psdGuide.binding.tab.todo", report.findings.size)
                                BindingFilterTab.AUTO -> tr("psdGuide.binding.tab.auto", report.automatic.size)
                                BindingFilterTab.ALL -> tr("psdGuide.binding.tab.all", report.layers.size)
                            }
                        },
                        enabled = !state.busy,
                        modifier = Modifier.handCursor(!state.busy),
                    )
                }
                Divider(color = colors.divider, thickness = 0.5.dp)
            }

            if (showSearch) {
                CompactTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("psdGuide.binding.search"),
                    enabled = !state.busy,
                    leadingIcon = { IconSearch(Modifier.size(12.dp), tint = colors.textMuted) },
                    trailingIcon = if (query.isEmpty()) null else {
                        {
                            CompactIconButton(
                                onClick = { query = "" },
                                enabled = !state.busy,
                                tooltip = tr("parameters.clearSearch"),
                                size = 16.dp,
                            ) {
                                IconClose(Modifier.size(8.dp), tint = colors.textMuted)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    height = 24.dp,
                )
            }

            var lastMissingPrompt by remember { mutableStateOf<SemanticTag?>(null) }
            if (activeMissingPrompt != null) lastMissingPrompt = activeMissingPrompt
            AnimatedVisibility(
                visible = activeMissingPrompt != null,
                enter = expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)) +
                    fadeIn(tween(Motion.Fade, easing = LinearOutSlowInEasing)),
                exit = shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) +
                    fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)),
            ) {
                lastMissingPrompt?.let { tag ->
                    GuideInfoBanner(
                        text = tr("psdGuide.binding.missingHint", partLabel(tag)),
                        tone = GuideBannerTone.WARNING,
                    )
                }
            }

            if (effectiveTab == BindingFilterTab.TODO && report.findings.isEmpty()) {
                GuideInfoBanner(tr("psdGuide.binding.clean"), GuideBannerTone.SUCCESS)
                if (boundedHeight) Spacer(Modifier.weight(1f))
            } else {
                BindingListRegion(
                    modifier = listModifier,
                    tab = effectiveTab,
                    state = state,
                    report = report,
                    layersById = layersById,
                    filteredFindings = filteredFindings,
                    autoEntries = autoEntries,
                    filteredLayers = filteredLayers,
                    findingThumbnails = findingThumbnails,
                    onSelectMissing = { tag ->
                        missingPromptTag = tag
                        query = ""
                        selectedTab = BindingFilterTab.ALL
                    },
                    onFocusLayers = { ids ->
                        missingPromptTag = null
                        state.toggleBindingFocus(ids)
                    },
                )
            }

            Divider(color = colors.divider, thickness = 0.5.dp)

            BindingSelectionInspector(
                focusedLayers = focusedLayers,
                report = report,
                state = state,
                maxHeight = inspectorMaxHeight,
                canStepPrev = currentNavIndex > 0,
                canStepNext = currentNavIndex in 0 until navigableFocuses.lastIndex,
                onStepPrev = {
                    if (currentNavIndex > 0) state.bindingFocus = navigableFocuses[currentNavIndex - 1]
                },
                onStepNext = {
                    if (currentNavIndex in 0 until navigableFocuses.lastIndex) {
                        state.bindingFocus = navigableFocuses[currentNavIndex + 1]
                    }
                },
            )
        }
    }
}
