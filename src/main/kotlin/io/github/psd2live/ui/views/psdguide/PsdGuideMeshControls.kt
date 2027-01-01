/**
 * Right-hand parameter tuning panel for the Mesh step: global mesh defaults editor and
 * focused-layer mesh override form with debounced live preview updates.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.application.WorkspacePsdGuide
import io.github.psd2live.core.MeshCoverage
import io.github.psd2live.core.MeshResolution
import io.github.psd2live.document.MeshTrace
import io.github.psd2live.document.MeshUnits
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PsdGuideState
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Right-hand parameter tuning module for the Mesh step:
 * dedicated exclusively to Global or Focused-layer mesh controls (layer selection lives in the left module).
 */
@Composable
internal fun MeshGuideControls(
    state: PsdGuideState,
    source: WorkspacePsdGuide.Candidate,
) {
    val guide = state.guide ?: return
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val layers = remember(source) { buildMeshGuideLayers(source) }
    val focusedLayer = remember(layers, state.meshFocus) {
        state.meshFocus?.let { id -> layers.firstOrNull { it.layerId == id } }
    }
    val enabled = !state.busy
    var showHints by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GuideNote(tr("psdGuide.step.mesh.desc"))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            if (focusedLayer != null) {
                GuideLayerThumbnail(
                    raster = focusedLayer.raster,
                    selected = true,
                    hovered = false,
                    size = 20.dp,
                )
            }
            Text(
                text = focusedLayer?.name ?: tr("psdGuide.mesh.scope.global"),
                style = typography.caption.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (focusedLayer != null) {
                CompactButton(
                    text = tr("psdGuide.mesh.scope.global"),
                    onClick = { state.selectMeshLayer(null) },
                    enabled = enabled,
                    height = 22.dp,
                )
            }
            MeshPanelInfoToggle(
                showHints = showHints,
                onToggle = { showHints = !showHints },
            )
            CompactButton(
                text = tr("psdGuide.mesh.resetAll"),
                onClick = state::resetAllMesh,
                enabled = enabled && state.hasCustomMeshSettings,
                height = 22.dp,
            )
        }

        if (focusedLayer == null) {
            GlobalMeshGuideEditor(
                state = state,
                guide = guide,
                source = source,
                layers = layers,
                showHints = showHints,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        } else {
            SelectedLayerMeshGuideForm(
                state = state,
                guide = guide,
                source = source,
                layer = focusedLayer,
                showHints = showHints,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GlobalMeshGuideEditor(
    state: PsdGuideState,
    guide: WorkspacePsdGuide,
    source: WorkspacePsdGuide.Candidate,
    layers: List<MeshGuideLayerGeometry>,
    showHints: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val applied = remember(source) { guide.globalMeshSettings(source) }
    var draft by remember(applied) { mutableStateOf(applied) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(draft, dragging, state.busy) {
        if (state.busy || draft == applied) return@LaunchedEffect
        delay(if (dragging) 200L else 80L)
        state.applyGlobalMesh(draft)
    }

    val scroll = rememberScrollState()
    val totalVertices = remember(layers) { layers.sumOf { it.vertexCount } }
    val totalTriangles = remember(layers) { layers.sumOf { it.triangleCount } }
    val artSource = source.model.analysis.source

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr("psdGuide.mesh.status.total", layers.size, totalVertices, totalTriangles),
                style = typography.captionSmall,
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (state.meshOverrideCount > 0) {
                GuideBadge(
                    text = tr("psdGuide.mesh.overrideCount", state.meshOverrideCount),
                    color = colors.highlight,
                    background = colors.highlight.copy(alpha = 0.14f),
                )
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MeshSettingsFields(
                    settings = draft.mesh,
                    onChange = { draft = draft.copy(mesh = it) },
                    enabled = !state.saving,
                    showHints = showHints,
                    onGestureStart = { dragging = true },
                    onGestureEnd = { dragging = false },
                    advancedExtra = {
                        MeshFormRow(label = tr("settings.alphaThreshold")) {
                            CompactNumberSpinner(
                                value = draft.alphaThreshold.toDouble(),
                                onValueChange = { draft = draft.copy(alphaThreshold = it.toInt().coerceIn(0, 255)) },
                                min = 0.0,
                                max = 255.0,
                                step = 1.0,
                                decimals = 0,
                                unit = tr("settings.unit.byte"),
                                enabled = !state.saving,
                                modifier = Modifier.weight(1f),
                                height = 22.dp,
                            )
                        }
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaThresholdHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.alphaCoverage,
                            onCheckedChange = { draft = draft.copy(alphaCoverage = it) },
                            label = tr("mesh.settings.alphaCoverage"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaCoverageHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        Text(
                            tr("mesh.settings.unitsGroup"),
                            style = typography.caption.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                            color = colors.textMuted,
                        )
                        CompactCheckbox(
                            checked = draft.units == MeshUnits.DOCUMENT,
                            onCheckedChange = { draft = draft.copy(units = if (it) MeshUnits.DOCUMENT else MeshUnits.PIXELS) },
                            label = tr("mesh.settings.unitsDocument"),
                            enabled = !state.saving,
                        )
                        if (showHints || draft.units == MeshUnits.DOCUMENT) {
                            val scale = MeshResolution.unitScale(draft.units, artSource.widthPx, artSource.heightPx)
                            Text(
                                if (showHints) tr("mesh.settings.unitsHint", MeshResolution.REFERENCE_SIDE.toString())
                                else tr("mesh.settings.unitsScale", String.format(Locale.ROOT, "%.2f", scale)),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.trace == MeshTrace.TEXTURE,
                            onCheckedChange = { draft = draft.copy(trace = if (it) MeshTrace.TEXTURE else MeshTrace.CANVAS) },
                            label = tr("mesh.settings.traceTexture"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.traceHint", MeshResolution.MAX_DETAIL.toInt().toString()),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                    },
                )
            }
            if (scroll.canScrollForward || scroll.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}

@Composable
private fun SelectedLayerMeshGuideForm(
    state: PsdGuideState,
    guide: WorkspacePsdGuide,
    source: WorkspacePsdGuide.Candidate,
    layer: MeshGuideLayerGeometry,
    showHints: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val layerId = layer.layerId
    val global = remember(source) { guide.globalMeshSettings(source) }
    val applied = remember(source, layerId) { guide.layerMeshSettings(source, layerId) }
    var draft by remember(layerId, applied) { mutableStateOf(applied) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(layerId, draft, dragging, state.busy) {
        if (state.busy || draft == applied) return@LaunchedEffect
        delay(if (dragging) 200L else 80L)
        state.applyLayerMesh(layerId, draft)
    }

    val scroll = rememberScrollState()
    val uncovered = remember(source, layerId) { MeshCoverage.uncovered(source.model, layerId) }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr(
                    "psdGuide.mesh.status.layerDetail",
                    layer.name,
                    layer.boundaryVertexCount,
                    layer.interiorVertexCount,
                    layer.triangleCount,
                ),
                style = typography.caption.copy(fontSize = 9.sp),
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (layer.overridden) {
                CompactButton(
                    text = tr("psdGuide.mesh.resetLayer"),
                    onClick = { state.resetLayerMesh(layerId) },
                    enabled = !state.busy && !state.saving,
                    height = 20.dp,
                )
            }
        }
        if (uncovered != null && uncovered >= 0.005f) {
            Text(
                text = tr("mesh.settings.uncovered", String.format(Locale.ROOT, "%.0f", uncovered * 100f)),
                style = typography.caption.copy(fontSize = 9.sp),
                color = colors.warning,
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scroll)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MeshSettingsFields(
                    settings = draft,
                    onChange = { draft = it },
                    enabled = !state.saving,
                    showHints = showHints,
                    onGestureStart = { dragging = true },
                    onGestureEnd = { dragging = false },
                    advancedExtra = {
                        MeshFormRow(label = tr("settings.alphaThreshold")) {
                            CompactNumberSpinner(
                                value = (draft.alphaThreshold ?: global.alphaThreshold).toDouble(),
                                onValueChange = { draft = draft.copy(alphaThreshold = it.toInt().coerceIn(0, 255)) },
                                min = 0.0,
                                max = 255.0,
                                step = 1.0,
                                decimals = 0,
                                unit = tr("settings.unit.byte"),
                                enabled = !state.saving,
                                modifier = Modifier.weight(1f),
                                height = 22.dp,
                            )
                        }
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaThresholdHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                        CompactCheckbox(
                            checked = draft.alphaCoverage ?: global.alphaCoverage,
                            onCheckedChange = { draft = draft.copy(alphaCoverage = it) },
                            label = tr("mesh.settings.alphaCoverage"),
                            enabled = !state.saving,
                        )
                        if (showHints) {
                            Text(
                                tr("mesh.settings.alphaCoverageHint"),
                                style = typography.caption.copy(fontSize = 9.sp),
                                color = colors.textMuted,
                            )
                        }
                    },
                )
            }
            if (scroll.canScrollForward || scroll.canScrollBackward) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp),
                )
            }
        }
    }
}
