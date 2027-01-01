/** Inspector panel dispatcher for selected bones, warp/rotation deformers, deform paths, and ArtMesh drawables. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.GeneratedOverrideIssue
import io.github.psd2live.core.GeneratedOverrideIssueKind
import io.github.psd2live.core.GeneratedOverrideOrphanReason
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.PuppetModel
import io.github.psd2live.rig.model.SurfaceSlice
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.WeightBindingSourceKind
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun InspectorPanelView(
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
    state: PSD2LiveState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val puppet = state.previewModel?.rig?.puppet

    // Resolve active selection
    val selectedDeformerId = state.selectedDeformerId
    val selectedLayerId = state.selectedLayerId
    val layerDrawableId = state.previewModel?.rig?.ownLayerIdByDrawableId?.entries?.firstOrNull { it.value == selectedLayerId }?.key
        ?: selectedLayerId

    // The skeleton is a target of its own; the editor that holds its selection is the one the tree drives.
    val boneEditor = skeletonEditor(state, viewModel)
    val selectedDeformer = puppet?.deformers?.firstOrNull { it.id.raw == selectedDeformerId }
    val selectedNativeBone = puppet?.bones?.firstOrNull { it.id.raw == selectedDeformerId || it.id.raw == boneEditor.selectedBoneId }
    val selectedDrawable = puppet?.drawables?.firstOrNull { it.id.raw == layerDrawableId || it.id.raw == selectedLayerId }
    // Overrides the last replay could not apply as recorded: the badge counts them all, the section lists the selection's.
    val overrideIssues = state.previewModel?.rig?.overrideIssues.orEmpty()
    var showAllOverrideIssues by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize().background(colors.panelBackground)) {
        // What is being inspected, and on which canvas when there are several.
        PanelToolbar {
            val selectedName = if (boneEditor.skeletonSelected) {
                boneEditor.currentSkeleton?.bone(boneEditor.selectedBoneId ?: "")?.name ?: selectedNativeBone?.name
            } else selectedDeformer?.name ?: selectedNativeBone?.name ?: selectedDrawable?.name
            if (selectedName != null) {
                PanelToolbarTitle(selectedName, modifier = Modifier.padding(start = 4.dp).weight(1f))
            } else {
                PanelToolbarText(tr("tab.inspector"), modifier = Modifier.padding(start = 4.dp).weight(1f))
            }
            if (state.activeWorkspace.canvases.size > 1) {
                PanelToolbarText(viewModel.canvasTitle(state.activeCanvas), modifier = Modifier.widthIn(max = 108.dp))
            }
            if (overrideIssues.isNotEmpty()) {
                PanelToolbarText(
                    tr("inspector.overrides.badge", overrideIssues.size),
                    color = colors.warning,
                    modifier = Modifier
                        .clip(RoundedCornerShape(3.dp))
                        .clickable { showAllOverrideIssues = !showAllOverrideIssues }
                        .padding(horizontal = 4.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 6.dp, horizontal = 6.dp),
        ) {
            val selectedId = selectedDeformer?.id?.raw ?: selectedDrawable?.id?.raw
            val shownIssues = if (showAllOverrideIssues) overrideIssues else overrideIssues.filter { it.id == selectedId }
            if (puppet != null && shownIssues.isNotEmpty()) {
                GeneratedOverrideIssueList(shownIssues, puppet)
                Spacer(modifier = Modifier.height(6.dp))
            }
            when {
                boneEditor.skeletonSelected && boneEditor.currentSkeleton != null -> BoneInspector(boneEditor, viewModel, state)
                selectedDeformer == null && selectedNativeBone != null -> {
                    NativeBoneInspector(
                        bone = selectedNativeBone,
                        puppet = puppet,
                        editor = editor,
                        viewModel = viewModel,
                    )
                }
                selectedDeformer is Deformer.Warp -> {
                    WarpDeformerInspector(
                        warp = selectedDeformer,
                        allParts = puppet.parts.map { it.id.raw to it.name },
                        allDeformers = puppet.deformers.map { it.id.raw to it.name },
                        editor = editor,
                        viewModel = viewModel,
                    )
                }
                selectedDeformer is Deformer.Rotation -> {
                    RotationDeformerInspector(
                        rotation = selectedDeformer,
                        allParts = puppet.parts.map { it.id.raw to it.name },
                        allDeformers = puppet.deformers.map { it.id.raw to it.name },
                        editor = editor,
                        viewModel = viewModel,
                    )
                }
                selectedDrawable != null -> {
                    val activePath = editor.selectedPath()?.takeIf { it.drawableId == selectedDrawable.id }
                    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (activePath != null) {
                            DeformPathInspector(
                                path = activePath,
                                drawable = selectedDrawable,
                                editor = editor,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Divider(color = colors.border.copy(alpha = 0.55f), thickness = 1.dp)
                            Spacer(modifier = Modifier.height(4.dp))
                        }
                        ArtMeshInspector(
                            // A bang's window in the eyes is the finished rig's: its masks show and edit as the document has them.
                            drawable = state.previewModel.rig.authoredMasksOf(selectedDrawable),
                            allParts = puppet.parts.map { it.id.raw to it.name },
                            allDeformers = puppet.deformers.map { it.id.raw to it.name },
                            allDrawables = puppet.drawables.map { it.id.raw to it.name },
                            editor = editor,
                            viewModel = viewModel,
                            state = state,
                        )
                    }
                }
                else -> {
                    // Empty state
                    Box(
                        modifier = Modifier.fillMaxSize().padding(top = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = tr("inspector.noSelection"),
                                style = typography.body.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
                                color = colors.textMuted,
                            )
                            Text(
                                text = tr("inspector.noSelectionHint"),
                                style = typography.caption.copy(fontSize = 10.5.sp),
                                color = colors.textDisabled,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Cubism-style deform-path inspector: curve width/hardness, per-point fold line, and target mesh. */
@Composable
private fun DeformPathInspector(
    path: DeformPath,
    drawable: Drawable,
    editor: CanvasEditor,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val pointIndex = editor.pathPoint.takeIf { it in path.points.indices }
    val selectedPoint = pointIndex?.let { path.points[it] }
    val editable = editor.editable && !editor.busy

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        InspectorSectionBox(title = tr("inspector.pathCurve")) {
            InspectorFormRow(label = tr("inspector.deformPathWidth")) {
                CompactNumberSpinner(
                    value = path.width.toDouble(),
                    onValueChange = { w ->
                        if (editable) editor.changePath { it.copy(width = w.toFloat().coerceAtLeast(0f)) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    min = 0.0,
                    max = 100000.0,
                    decimals = 2,
                    step = 1.0,
                    unit = "px",
                    enabled = editable,
                    height = 23.dp,
                )
            }

            InspectorFormRow(label = tr("inspector.deformPathHardness")) {
                CompactNumberSpinner(
                    value = path.hardness.toDouble(),
                    onValueChange = { h ->
                        if (editable) editor.changePath { it.copy(hardness = h.toFloat().coerceIn(0f, 100f)) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    min = 0.0,
                    max = 100.0,
                    decimals = 2,
                    step = 1.0,
                    unit = "%",
                    enabled = editable,
                    height = 23.dp,
                )
            }

            InspectorFormRow(label = tr("inspector.pathClosed")) {
                CompactCheckbox(
                    checked = path.closed,
                    onCheckedChange = { closed ->
                        if (!editable) return@CompactCheckbox
                        if (closed && path.points.size < 3) return@CompactCheckbox
                        editor.changePath { it.copy(closed = closed) }
                    },
                    enabled = editable && (path.closed || path.points.size >= 3),
                )
            }

            InspectorFormRow(label = tr("inspector.pathEditLevel")) {
                CompactDropdown(
                    items = listOf(2 to "L2", 3 to "L3"),
                    selectedItem = path.editLevel to "L${path.editLevel}",
                    onItemSelected = { (level, _) ->
                        if (!editable) return@CompactDropdown
                        editor.changePath { it.copy(editLevel = level) }
                        editor.pathLevel = level
                    },
                    itemLabel = { it.second },
                    modifier = Modifier.fillMaxWidth(),
                    height = 23.dp,
                    enabled = editable,
                )
            }
        }

        // Per-control-point fold line flag
        InspectorFormRow(label = tr("inspector.foldLine")) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompactCheckbox(
                    checked = selectedPoint?.corner == true,
                    onCheckedChange = { corner ->
                        if (!editable || pointIndex == null) return@CompactCheckbox
                        editor.changePath { p ->
                            p.copy(
                                points = p.points.mapIndexed { i, pt ->
                                    if (i == pointIndex) pt.copy(corner = corner) else pt
                                },
                            )
                        }
                    },
                    enabled = editable && selectedPoint != null,
                )
                Text(
                    text = pointIndex?.let { "${it + 1}/${path.points.size}" } ?: tr("inspector.pathPointNone"),
                    style = typography.caption.copy(fontSize = 10.5.sp),
                    color = if (selectedPoint != null) colors.textMuted else colors.textDisabled,
                )
            }
        }

        InspectorSectionBox(title = tr("inspector.pathTarget")) {
            InspectorFormRow(label = tr("inspector.pathMain")) {
                CompactTextField(
                    value = drawable.name.ifBlank { drawable.id.raw },
                    onValueChange = {},
                    enabled = false,
                    modifier = Modifier.fillMaxWidth(),
                    height = 23.dp,
                )
            }
        }
    }
}

/** Generated overrides that did not apply as recorded, localized from their kind and reason codes. */
@Composable
private fun GeneratedOverrideIssueList(issues: List<GeneratedOverrideIssue>, puppet: PuppetModel) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    InspectorSectionBox(tr("inspector.overrides.title")) {
        issues.forEach { issue ->
            val name = puppet.deformers.firstOrNull { it.id.raw == issue.id }?.name
                ?: puppet.drawables.firstOrNull { it.id.raw == issue.id }?.name ?: issue.id
            val key = issue.key.toSortedMap().entries.joinToString(", ") { (id, value) -> "$id=$value" }
            val text = when (issue.kind) {
                GeneratedOverrideIssueKind.CONFLICT -> issue.channel?.let { channel ->
                    val label = channel.split('_').let { words -> words.first() + words.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }
                    tr("inspector.overrides.channelConflict", name, key, tr("inspector.$label"), issue.generator)
                } ?: tr("inspector.overrides.conflict", name, key, issue.points, issue.total, issue.generator)
                GeneratedOverrideIssueKind.ORPHANED -> tr(
                    "inspector.overrides.orphaned",
                    name,
                    key,
                    issue.generator,
                    tr("inspector.overrides.reason.${(issue.reason ?: GeneratedOverrideOrphanReason.MISSING_KEYFORM).wire}"),
                )
            }
            Text(text = text, style = typography.caption.copy(fontSize = 10.5.sp), color = colors.warning)
        }
    }
}

@Composable
internal fun DeformInfluencesInspectorSection(
    drawable: Drawable,
    puppet: PuppetModel,
    editor: CanvasEditor,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    InspectorSectionBox(title = tr("inspector.influences")) {
        if (drawable.influences.isEmpty()) {
            Text(
                text = tr("inspector.influences.empty"),
                style = typography.caption.copy(fontSize = 10.sp),
                color = colors.textMuted,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (infl in drawable.influences) {
                    val (srcKind, srcId, srcName) = when (val src = infl.source) {
                        is InfluenceSource.Bone -> Triple(
                            WeightBindingSourceKind.BONE,
                            src.boneId.raw,
                            puppet.bones.firstOrNull { it.id == src.boneId }?.name ?: src.boneId.raw,
                        )
                        is InfluenceSource.DeformerChain -> Triple(
                            WeightBindingSourceKind.DEFORMER_CHAIN,
                            src.deformerId?.raw,
                            src.deformerId?.let { id -> puppet.deformers.firstOrNull { it.id == id }?.name ?: id.raw }
                                ?: tr("editor.weightBinding.canvasRoot"),
                        )
                    }
                    val weightedCount = infl.weights.count { abs(it) > 1e-5f }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.panelElevated, RoundedCornerShape(3.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "$srcName · ${tr("editor.weightBinding.blendMode.${infl.blendMode.name.lowercase()}")}",
                                style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "${(infl.intensity * 100f).roundToInt()}%",
                                style = typography.caption.copy(fontSize = 10.sp),
                                color = colors.textMuted,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = tr("inspector.influences.vertices", weightedCount) +
                                    if (infl.intensityChannels.isNotEmpty()) " · ${tr("inspector.influences.channels", infl.intensityChannels.size)}" else "",
                                style = typography.caption.copy(fontSize = 9.5.sp),
                                color = colors.textMuted,
                                modifier = Modifier.weight(1f),
                            )
                            CompactButton(
                                text = tr("editor.weightBinding.paintThis"),
                                onClick = {
                                    editor.openUnifiedWeightBinding(
                                        drawableId = drawable.id.raw,
                                        sourceKind = srcKind,
                                        sourceId = srcId,
                                        influenceId = infl.id,
                                    )
                                },
                                enabled = editor.editable,
                                height = 20.dp,
                            )
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .handCursor()
                                    .clickable(enabled = editor.editable) {
                                        editor.removeMeshInfluence(drawable.id.raw, infl.id, srcKind, srcId)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                IconClose(Modifier.size(9.dp), colors.textMuted)
                            }
                        }
                    }
                }
            }
        }
        CompactButton(
            text = tr("editor.weightBinding.openUnified"),
            onClick = {
                editor.openUnifiedWeightBinding(
                    drawableId = drawable.id.raw,
                    sourceKind = if (puppet.bones.isNotEmpty()) WeightBindingSourceKind.BONE
                    else WeightBindingSourceKind.DEFORMER_CHAIN,
                    sourceId = puppet.bones.firstOrNull()?.id?.raw ?: puppet.deformers.firstOrNull()?.id?.raw,
                )
            },
            enabled = editor.editable,
            modifier = Modifier.fillMaxWidth(),
            height = 22.dp,
        )
    }
}

@Composable
internal fun SurfaceSlicesInspectorSection(
    slices: List<SurfaceSlice>,
    hostName: String,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    InspectorSectionBox(title = tr("inspector.surfaceSlices")) {
        Text(
            text = tr("inspector.surfaceSlices.sharedHost", hostName),
            style = typography.caption.copy(fontSize = 9.5.sp),
            color = colors.textMuted,
        )
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for (slice in slices) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.panelElevated, RoundedCornerShape(3.dp))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = slice.name,
                        style = typography.caption.copy(fontSize = 10.5.sp),
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${tr("inspector.surfaceSlices.triangles", slice.indices.size / 3)} · #${slice.drawOrder.roundToInt()}",
                        style = typography.caption.copy(fontSize = 9.5.sp),
                        color = colors.textMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun NativeBoneInspector(
    bone: Bone,
    puppet: PuppetModel,
    editor: CanvasEditor,
    @Suppress("UNUSED_PARAMETER") viewModel: PSD2LiveViewModel,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val parentName = bone.parent?.let { pid ->
        puppet.bones.firstOrNull { it.id.raw == pid }?.name
            ?: puppet.deformers.firstOrNull { it.id.raw == pid }?.name
            ?: pid
    } ?: tr("inspector.none")
    val boundMeshes = puppet.drawables.filter { d ->
        d.influences.any { it.source == InfluenceSource.Bone(bone.id) }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InspectorSectionBox(title = tr("inspector.bone.native")) {
            InspectorFormRow(tr("inspector.name")) {
                Text(bone.name, style = typography.body.copy(fontSize = 11.sp), color = colors.textPrimary)
            }
            InspectorFormRow(tr("inspector.id")) {
                Text(bone.id.raw, style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
            }
            InspectorFormRow(tr("inspector.bone.parent")) {
                Text(parentName, style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textPrimary)
            }
            InspectorFormRow(tr("inspector.bone.restPos")) {
                Text("${"%.1f".format(bone.restX)}, ${"%.1f".format(bone.restY)}", style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
            }
            InspectorFormRow(tr("inspector.bone.restAngle")) {
                Text("${"%.1f".format(bone.restAngle)}°", style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
            }
            InspectorFormRow(tr("inspector.bone.length")) {
                Text("${"%.1f".format(bone.length)} px", style = typography.caption.copy(fontSize = 10.5.sp), color = colors.textMuted)
            }
            Text(
                text = tr("inspector.bone.realtimeHint"),
                style = typography.caption.copy(fontSize = 9.5.sp),
                color = colors.textMuted,
            )
        }
        InspectorSectionBox(title = tr("inspector.bone.boundMeshes")) {
            if (boundMeshes.isEmpty()) {
                Text(tr("inspector.influences.empty"), style = typography.caption.copy(fontSize = 10.sp), color = colors.textMuted)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (mesh in boundMeshes) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = mesh.name,
                                style = typography.caption.copy(fontSize = 10.5.sp),
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            CompactButton(
                                text = tr("editor.weightBinding.paintThis"),
                                onClick = {
                                    editor.openUnifiedWeightBinding(
                                        drawableId = mesh.id.raw,
                                        sourceKind = WeightBindingSourceKind.BONE,
                                        sourceId = bone.id.raw,
                                    )
                                },
                                enabled = editor.editable,
                                height = 20.dp,
                            )
                        }
                    }
                }
            }
        }
    }
}
