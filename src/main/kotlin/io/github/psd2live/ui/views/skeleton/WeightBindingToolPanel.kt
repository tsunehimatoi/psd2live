/** Unified weight-binding tool panel for painting bone, deformer-chain, and simulation weights. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.InfluenceBlendMode
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.WeightBindingSourceKind
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSectionHeader
import io.github.psd2live.ui.components.CompactToggleChip
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor

/**
 * Unified Weight Binding tool panel: paints 0..1 weights for any attached Bone, DeformerChain,
 * or Simulation group on a single mesh, or across overlapping meshes in one stroke when
 * Cross-Layer Sync (Seam Sync) is enabled.
 */
@Composable
internal fun WeightBindingToolPanel(
    editor: CanvasEditor,
    isBrush: Boolean,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val puppet = editor.model
    val primaryTarget = editor.target()?.takeIf { it.kind == "mesh" }
    val primaryDrawable = primaryTarget?.let { t -> puppet.drawables.firstOrNull { it.id.raw == t.id } }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = tr("editor.weightBinding.title"),
            style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
            color = colors.textPrimary,
        )
        Text(
            text = tr(if (isBrush) "editor.weightHint" else "editor.weightGradientHint"),
            style = typography.caption.copy(fontSize = 10.5.sp),
            color = colors.textMuted,
        )

        // Source kind selector: Bone / Deformer Chain / Simulation Group
        CompactSectionHeader(title = tr("editor.weightBinding.source"))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (kind in WeightBindingSourceKind.entries) {
                CompactToggleChip(
                    text = tr(kind.labelKey),
                    selected = editor.weightBindingSourceKind == kind,
                    onToggle = {
                        editor.weightBindingSourceKind = kind
                        editor.weightBindingInfluenceId = null
                        if (kind == WeightBindingSourceKind.BONE && editor.weightBindingSourceId == null) {
                            editor.weightBindingSourceId = puppet.bones.firstOrNull()?.id?.raw
                                ?: editor.currentSkeleton?.bones?.firstOrNull()?.id
                            editor.weightInfluenceBlendMode = InfluenceBlendMode.SKIN_DQS
                        } else if (kind == WeightBindingSourceKind.DEFORMER_CHAIN) {
                            editor.weightInfluenceBlendMode = InfluenceBlendMode.WEIGHTED_SUM
                        }
                    },
                    showCheckWhenSelected = false,
                    height = 24.dp,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Source target picker
        when (editor.weightBindingSourceKind) {
            WeightBindingSourceKind.BONE -> {
                val boneOptions = buildList {
                    for (b in puppet.bones) add(b.id.raw to b.name)
                    if (isEmpty()) {
                        editor.currentSkeleton?.bones?.forEach { b -> add(b.id to b.name) }
                    }
                }.ifEmpty { listOf("" to tr("editor.weightBinding.pickSource")) }
                val selected = boneOptions.firstOrNull { it.first == (editor.weightBindingSourceId ?: "") } ?: boneOptions.first()
                CompactDropdown(
                    items = boneOptions,
                    selectedItem = selected,
                    onItemSelected = {
                        editor.weightBindingSourceId = it.first.takeIf(String::isNotEmpty)
                        editor.weightBindingInfluenceId = null
                    },
                    itemLabel = { it.second },
                    modifier = Modifier.fillMaxWidth(),
                    height = 24.dp,
                )
            }
            WeightBindingSourceKind.DEFORMER_CHAIN -> {
                val deformerOptions = listOf("" to tr("editor.weightBinding.canvasRoot")) +
                    puppet.deformers.map { it.id.raw to it.name }
                val selected = deformerOptions.firstOrNull { it.first == (editor.weightBindingSourceId ?: "") } ?: deformerOptions.first()
                CompactDropdown(
                    items = deformerOptions,
                    selectedItem = selected,
                    onItemSelected = {
                        editor.weightBindingSourceId = it.first.takeIf(String::isNotEmpty)
                        editor.weightBindingInfluenceId = null
                    },
                    itemLabel = { it.second },
                    modifier = Modifier.fillMaxWidth(),
                    height = 24.dp,
                )
            }
            WeightBindingSourceKind.SIMULATION -> {
                val kinds = io.github.psd2live.ui.PAINTED_GROUP_KINDS
                CompactDropdown(
                    items = kinds,
                    selectedItem = editor.weightGroupKind,
                    onItemSelected = { editor.weightGroupKind = it },
                    itemLabel = { tr("sim.group.${it.jsonName}") },
                    modifier = Modifier.fillMaxWidth(),
                    height = 24.dp,
                )
            }
        }

        // Blend mode & Intensity for Bone / DeformerChain influences
        if (editor.weightBindingSourceKind != WeightBindingSourceKind.SIMULATION) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CompactDropdown(
                    items = InfluenceBlendMode.entries,
                    selectedItem = editor.weightInfluenceBlendMode,
                    onItemSelected = { editor.weightInfluenceBlendMode = it },
                    itemLabel = { tr("editor.weightBinding.blendMode.${it.name.lowercase()}") },
                    modifier = Modifier.weight(1f),
                    height = 24.dp,
                )
                CompactNumberSpinner(
                    value = (editor.weightInfluenceIntensity * 100f).toDouble(),
                    onValueChange = { editor.weightInfluenceIntensity = (it.toFloat() / 100f).coerceIn(0f, 1f) },
                    min = 0.0,
                    max = 100.0,
                    step = 5.0,
                    decimals = 0,
                    unit = "%",
                    modifier = Modifier.width(74.dp),
                    height = 24.dp,
                )
            }
        }

        // Cross-Layer Sync (Seam Sync) toggle
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.panelElevated, RoundedCornerShape(Corners.Control))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CompactToggleChip(
                text = tr("editor.weightBinding.crossLayerSync"),
                selected = editor.weightSyncCrossLayer,
                onToggle = { editor.weightSyncCrossLayer = !editor.weightSyncCrossLayer },
                height = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = if (editor.weightSyncCrossLayer) {
                    tr("editor.weightBinding.crossLayerSync.count", editor.weightBindingMeshTargets().size)
                } else {
                    tr("editor.weightBinding.crossLayerSync.hint")
                },
                style = typography.caption.copy(fontSize = 10.sp),
                color = if (editor.weightSyncCrossLayer) colors.accent else colors.textMuted,
            )
        }

        // Quick weight operations
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CompactButton(
                text = tr("editor.weightFill"),
                onClick = { editor.fillVertexGroup(1f) },
                enabled = editor.editable && primaryTarget != null,
                modifier = Modifier.weight(1f),
                height = 24.dp,
            )
            CompactButton(
                text = tr("editor.weightClear"),
                onClick = { editor.fillVertexGroup(0f) },
                enabled = editor.editable && primaryTarget != null,
                modifier = Modifier.weight(1f),
                height = 24.dp,
            )
            CompactButton(
                text = tr("editor.weightInvert"),
                onClick = { editor.invertVertexGroup() },
                enabled = editor.editable && primaryTarget != null,
                modifier = Modifier.weight(1f),
                height = 24.dp,
            )
        }

        // Attached influences on the primary mesh for quick switching
        if (primaryDrawable != null && primaryDrawable.influences.isNotEmpty()) {
            CompactSectionHeader(title = tr("inspector.influences"))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (infl in primaryDrawable.influences) {
                    val (srcKind, srcId, srcLabel) = when (val s = infl.source) {
                        is InfluenceSource.Bone -> Triple(
                            WeightBindingSourceKind.BONE,
                            s.boneId.raw,
                            puppet.bones.firstOrNull { it.id == s.boneId }?.name ?: s.boneId.raw,
                        )
                        is InfluenceSource.DeformerChain -> Triple(
                            WeightBindingSourceKind.DEFORMER_CHAIN,
                            s.deformerId?.raw,
                            s.deformerId?.let { id -> puppet.deformers.firstOrNull { it.id == id }?.name ?: id.raw }
                                ?: tr("editor.weightBinding.canvasRoot"),
                        )
                    }
                    val active = editor.weightBindingSourceKind == srcKind &&
                        editor.weightBindingSourceId == srcId &&
                        (editor.weightBindingInfluenceId == null || editor.weightBindingInfluenceId == infl.id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Corners.Control))
                            .background(if (active) colors.accent.copy(alpha = 0.16f) else colors.panelElevated)
                            .handCursor()
                            .clickable {
                                editor.weightBindingSourceKind = srcKind
                                editor.weightBindingSourceId = srcId
                                editor.weightBindingInfluenceId = infl.id
                                editor.weightInfluenceBlendMode = infl.blendMode
                                editor.weightInfluenceIntensity = infl.intensity
                            }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = srcLabel,
                                style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal),
                                color = if (active) colors.accent else colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = tr("editor.weightBinding.blendMode.${infl.blendMode.name.lowercase()}") +
                                    " · ${(infl.intensity * 100f).toInt()}%" +
                                    if (infl.intensityChannels.isNotEmpty()) " · ${tr("inspector.influences.channels", infl.intensityChannels.size)}" else "",
                                style = typography.caption.copy(fontSize = 9.5.sp),
                                color = colors.textMuted,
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
