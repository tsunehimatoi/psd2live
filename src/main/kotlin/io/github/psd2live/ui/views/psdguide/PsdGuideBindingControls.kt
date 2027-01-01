/**
 * Binding step list and inspector widgets: filterable finding/layer rows, duplicate-finding
 * thumbnails, and pinned semantic tag/side classification editor.
 */
package io.github.psd2live.ui.views

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.PsdGuideBindings
import io.github.psd2live.core.ClassifiedLayer
import io.github.psd2live.core.textureLayer
import io.github.psd2live.document.LayerClassificationOverride
import io.github.psd2live.document.SemanticTag
import io.github.psd2live.document.Side
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactCategorizedSelect
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.IconUndo
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.Spacing
import io.github.psd2live.ui.theme.handCursor
import io.github.psd2live.ui.views.texture.GlidingSegments
import io.github.psd2live.ui.views.texture.MenuGlide
import io.github.psd2live.ui.views.texture.glideItem

@Composable
internal fun BindingListRegion(
    modifier: Modifier,
    tab: BindingFilterTab,
    state: PsdGuideState,
    report: PsdGuideBindings.Result,
    layersById: Map<String, ClassifiedLayer>,
    filteredFindings: List<PsdGuideBindings.Finding>,
    autoEntries: List<Triple<String, LayerClassificationOverride, ClassifiedLayer>>,
    filteredLayers: List<ClassifiedLayer>,
    findingThumbnails: Int,
    onSelectMissing: (SemanticTag) -> Unit,
    onFocusLayers: (List<String>) -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val enabled = !state.busy

    key(tab) {
        val listState = rememberLazyListState()
        val focusKey = state.bindingFocus
        LaunchedEffect(focusKey, tab, filteredFindings, autoEntries, filteredLayers) {
            if (focusKey.isEmpty()) return@LaunchedEffect
            val targetIndex = when (tab) {
                BindingFilterTab.TODO -> filteredFindings.indexOfFirst {
                    it.layers == focusKey || focusKey.any(it.layers::contains)
                }
                BindingFilterTab.AUTO -> autoEntries.indexOfFirst { (id, _, _) -> id in focusKey }
                BindingFilterTab.ALL -> filteredLayers.indexOfFirst { it.source.id.raw in focusKey }
            }
            if (targetIndex >= 0) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val start = listState.layoutInfo.viewportStartOffset
                val end = listState.layoutInfo.viewportEndOffset
                val alreadyVisible = visible.any { it.index == targetIndex && it.offset >= start && it.offset + it.size <= end }
                if (!alreadyVisible) listState.scrollToItem(targetIndex)
            }
        }

        val listShape = RoundedCornerShape(Corners.Control)
        Box(
            modifier = modifier
                .clip(listShape)
                .background(colors.panelBackground, listShape)
                .border(1.dp, colors.divider, listShape)
                .padding(4.dp),
        ) {
            MenuGlide(Modifier.fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 2.dp, end = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    when (tab) {
                        BindingFilterTab.TODO -> {
                            if (filteredFindings.isEmpty()) {
                                item("empty-todo") {
                                    GuideNote(
                                        text = "0 / ${report.findings.size}",
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                }
                            } else {
                                itemsIndexed(
                                    items = filteredFindings,
                                    key = { idx, f -> "${f.kind}:${f.tag}:${f.layers.joinToString(",")}:$idx" },
                                ) { _, finding ->
                                    val isMissing = finding.kind == PsdGuideBindings.Kind.MISSING || finding.layers.isEmpty()
                                    val selected = !isMissing && state.bindingFocus == finding.layers
                                    val badgeColor = when (finding.kind) {
                                        PsdGuideBindings.Kind.MISSING -> colors.error
                                        PsdGuideBindings.Kind.SIDE,
                                        PsdGuideBindings.Kind.CONFLICT,
                                        PsdGuideBindings.Kind.DUPLICATE,
                                        -> colors.warning
                                        PsdGuideBindings.Kind.UNKNOWN -> colors.textMuted
                                    }
                                    val badgeBg = when (finding.kind) {
                                        PsdGuideBindings.Kind.MISSING -> colors.errorContainer
                                        PsdGuideBindings.Kind.SIDE,
                                        PsdGuideBindings.Kind.CONFLICT,
                                        PsdGuideBindings.Kind.DUPLICATE,
                                        -> colors.warning.copy(alpha = 0.14f)
                                        PsdGuideBindings.Kind.UNKNOWN -> colors.controlBackground
                                    }
                                    val title = if (isMissing) {
                                        partLabel(finding.tag)
                                    } else {
                                        finding.layers.mapNotNull { layersById[it]?.source?.name }.joinToString(" / ")
                                    }
                                    val trailing = if (!isMissing && finding.tag != SemanticTag.UNKNOWN) {
                                        partLabel(finding.tag)
                                    } else null

                                    BindingListRow(
                                        selected = selected,
                                        enabled = enabled,
                                        onClick = {
                                            if (isMissing) onSelectMissing(finding.tag)
                                            else onFocusLayers(finding.layers)
                                        },
                                    ) {
                                        BindingFindingThumbnails(finding.layers.mapNotNull(layersById::get), selected, findingThumbnails)
                                        GuideBadge(
                                            text = tr("psdGuide.binding.kind.${finding.kind.name.lowercase()}"),
                                            color = badgeColor,
                                            background = badgeBg,
                                        )
                                        Text(
                                            text = title,
                                            style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                                            color = if (selected) colors.selectionText else colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (trailing != null) {
                                            Text(
                                                text = trailing,
                                                style = typography.captionSmall,
                                                color = if (selected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 92.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        BindingFilterTab.AUTO -> {
                            if (autoEntries.isEmpty()) {
                                item("empty-auto") {
                                    GuideNote(
                                        text = "0 / ${report.automatic.size}",
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                }
                            } else {
                                items(autoEntries, key = { (id, _, _) -> id }) { (id, value, layer) ->
                                    val selected = state.bindingFocus == listOf(id)
                                    BindingListRow(
                                        selected = selected,
                                        enabled = enabled,
                                        onClick = { state.toggleBindingFocus(listOf(id)) },
                                    ) {
                                        GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
                                        Text(
                                            text = layer.source.name,
                                            style = typography.body.copy(
                                                fontSize = 11.5.sp,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) colors.selectionText else colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        GuideBadge(
                                            text = sideLabel(value.side),
                                            color = colors.highlight,
                                            background = colors.highlightContainer,
                                        )
                                        CompactIconButton(
                                            onClick = { state.classify(id, PsdGuideBindings.classification(layer)) },
                                            enabled = enabled,
                                            tooltip = tr("psdGuide.binding.undo"),
                                            size = 22.dp,
                                        ) {
                                            IconUndo(
                                                modifier = Modifier.size(12.dp),
                                                tint = if (enabled) colors.textPrimary else colors.textDisabled,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        BindingFilterTab.ALL -> {
                            if (filteredLayers.isEmpty()) {
                                item("empty-all") {
                                    GuideNote(
                                        text = "0 / ${report.layers.size}",
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                                    )
                                }
                            } else {
                                items(filteredLayers, key = { it.source.id.raw }) { layer ->
                                    val id = layer.source.id.raw
                                    val value = effectiveClassification(report, layer)
                                    val selected = id in state.bindingFocus
                                    BindingListRow(
                                        selected = selected,
                                        enabled = enabled,
                                        onClick = { state.toggleBindingFocus(listOf(id)) },
                                    ) {
                                        GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                        ) {
                                            Text(
                                                text = layer.source.name,
                                                style = typography.body.copy(
                                                    fontSize = 11.5.sp,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                ),
                                                color = if (selected) colors.selectionText else colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (layer.source.groupPath.isNotBlank()) {
                                                Text(
                                                    text = layer.source.groupPath,
                                                    style = typography.captionSmall,
                                                    color = if (selected) colors.selectionText.copy(alpha = 0.8f) else colors.textMuted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = partLabel(value.tag),
                                                style = typography.captionSmall,
                                                color = when {
                                                    selected -> colors.selectionText
                                                    value.tag == SemanticTag.UNKNOWN -> colors.textMuted
                                                    else -> colors.textPrimary
                                                },
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.widthIn(max = 96.dp),
                                            )
                                            if (value.side != Side.NONE) {
                                                val autoFixed = id in report.automatic
                                                GuideBadge(
                                                    text = sideLabel(value.side),
                                                    color = if (autoFixed) colors.highlight else colors.accent,
                                                    background = if (autoFixed) colors.highlightContainer else colors.accent.copy(alpha = 0.16f),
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
            if (listState.canScrollForward || listState.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(listState),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}

/** Up to [limit] thumbnails of a finding's layers: duplicates share a name, so their artwork is what tells them apart. */
@Composable
private fun BindingFindingThumbnails(layers: List<ClassifiedLayer>, selected: Boolean, limit: Int) {
    if (layers.isEmpty()) return
    val colors = LocalToolColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        layers.take(limit).forEach { layer ->
            GuideLayerThumbnail(layer.source.textureLayer.raster, selected)
        }
        if (layers.size > limit) {
            Text(
                text = "+${layers.size - limit}",
                style = LocalToolTypography.current.captionSmall,
                color = if (selected) colors.selectionText.copy(alpha = 0.85f) else colors.textMuted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BindingListRow(
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalToolColors.current
    val shape = RoundedCornerShape(Corners.Control)
    val rowBg by animateColorAsState(
        targetValue = if (selected) colors.selection else Color.Transparent,
        animationSpec = tween(Motion.Instant),
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) colors.accent.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(Motion.Instant),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 28.dp)
            .glideItem(enabled && !selected)
            .clip(shape)
            .background(rowBg, shape)
            .border(1.dp, borderColor, shape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .handCursor(enabled)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
internal fun BindingSelectionInspector(
    focusedLayers: List<ClassifiedLayer>,
    report: PsdGuideBindings.Result,
    state: PsdGuideState,
    maxHeight: Dp,
    canStepPrev: Boolean,
    canStepNext: Boolean,
    onStepPrev: () -> Unit,
    onStepNext: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    if (focusedLayers.isEmpty()) {
        GuideSectionCard {
            GuideNote(tr("psdGuide.binding.emptySelection"))
        }
        return
    }

    val cardShape = RoundedCornerShape(Corners.Panel)
    val scrollModifier = when {
        maxHeight != Dp.Unspecified -> Modifier
            .heightIn(max = maxHeight)
            .verticalScroll(rememberScrollState())
        focusedLayers.size > 2 -> Modifier
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState())
        else -> Modifier
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(colors.panelBackground, cardShape)
            .border(1.dp, colors.divider, cardShape)
            .padding(10.dp)
            .then(scrollModifier),
        verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
    ) {
        val seenFindings = hashSetOf<PsdGuideBindings.Finding>()
        focusedLayers.forEachIndexed { index, layer ->
            val id = layer.source.id.raw
            val value = effectiveClassification(report, layer)
            val findingForLayer = report.findings.firstOrNull { id in it.layers }?.takeIf { seenFindings.add(it) }
            if (index > 0) {
                Divider(
                    color = colors.divider.copy(alpha = 0.6f),
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
            key(id) {
                val fullPath = listOf(layer.source.groupPath, layer.source.name)
                    .filter { it.isNotBlank() }
                    .joinToString(" / ")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
                ) {
                    GuideLayerThumbnail(layer.source.textureLayer.raster, selected = false, size = 36.dp)
                    Text(
                        text = fullPath,
                        style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (id in report.manual) {
                        CompactIconButton(
                            onClick = { state.classify(id, PsdGuideBindings.classification(layer)) },
                            enabled = !state.busy,
                            tooltip = tr("psdGuide.binding.resetLayer"),
                            size = 22.dp,
                        ) {
                            IconReset(
                                modifier = Modifier.size(12.dp),
                                tint = if (!state.busy) colors.textPrimary else colors.textDisabled,
                            )
                        }
                    }
                    if (index == 0 && (canStepPrev || canStepNext)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            CompactIconButton(
                                onClick = onStepPrev,
                                enabled = !state.busy && canStepPrev,
                                tooltip = tr("psdGuide.binding.prevItem"),
                                size = 22.dp,
                            ) {
                                IconChevron(
                                    expanded = false,
                                    tint = if (!state.busy && canStepPrev) colors.textPrimary else colors.textDisabled,
                                    modifier = Modifier.size(10.dp).rotate(-90f),
                                )
                            }
                            CompactIconButton(
                                onClick = onStepNext,
                                enabled = !state.busy && canStepNext,
                                tooltip = tr("psdGuide.binding.nextItem"),
                                size = 22.dp,
                            ) {
                                IconChevron(
                                    expanded = false,
                                    tint = if (!state.busy && canStepNext) colors.textPrimary else colors.textDisabled,
                                    modifier = Modifier.size(10.dp).rotate(90f),
                                )
                            }
                        }
                    }
                }

                if (findingForLayer != null) {
                    val reason = tr("psdGuide.binding.${findingForLayer.kind.name.lowercase()}", partLabel(findingForLayer.tag))
                    val reasonColor = when (findingForLayer.kind) {
                        PsdGuideBindings.Kind.SIDE,
                        PsdGuideBindings.Kind.CONFLICT,
                        PsdGuideBindings.Kind.DUPLICATE,
                        -> colors.warning
                        PsdGuideBindings.Kind.MISSING -> colors.error
                        PsdGuideBindings.Kind.UNKNOWN -> colors.textMuted
                    }
                    Text(
                        text = reason,
                        style = typography.caption,
                        color = reasonColor,
                    )
                }

                InspectorFormRow(tr("psdGuide.binding.part"), labelWidth = 72.dp) {
                    CompactCategorizedSelect(
                        columns = semanticTagMenuColumns(),
                        selected = value.tag,
                        label = ::partLabel,
                        onSelect = { tag ->
                            state.classify(id, value.copy(tag = tag, role = value.role?.takeIf { it.fits(tag) }))
                        },
                        enabled = !state.busy,
                        columnWidth = 134.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                InspectorFormRow(tr("psdGuide.binding.sideLabel"), labelWidth = 72.dp) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Corners.Control))
                            .background(colors.inputBackground)
                            .border(1.dp, colors.divider, RoundedCornerShape(Corners.Control))
                            .padding(2.dp)
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        GlidingSegments(
                            choices = Side.entries,
                            selected = value.side,
                            onSelect = { side -> state.classify(id, value.copy(side = side)) },
                            label = ::sideLabel,
                            enabled = !state.busy,
                            modifier = Modifier.handCursor(!state.busy),
                        )
                    }
                }
            }
        }
    }
}
