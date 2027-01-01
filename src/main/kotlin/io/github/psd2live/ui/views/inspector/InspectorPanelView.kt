package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.heightIn
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.AppDropdownMenu
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.core.authoredMasksOf
import io.github.psd2live.core.GeneratedOverrideIssue
import io.github.psd2live.core.GeneratedOverrideIssueKind
import io.github.psd2live.core.GeneratedOverrideOrphanReason
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.components.AUTO_MULTI_COLUMN_THRESHOLD
import io.github.psd2live.ui.components.CategorizedMenuGrid
import io.github.psd2live.ui.components.ColorPickerPopupContent
import io.github.psd2live.ui.components.distributeMenuColumns
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.rig.edit.withDeformerPart
import io.github.psd2live.rig.edit.withDeformerQuadTransform
import io.github.psd2live.rig.edit.withDrawableDrawOrder
import io.github.psd2live.rig.edit.withOrgChildMoved
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.Bone
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.DeformInfluence
import io.github.psd2live.rig.model.DeformPath
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.InfluenceSource
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.rig.model.SurfaceSlice
import kotlin.math.roundToInt
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.theme.handCursor
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import io.github.psd2live.ui.theme.Motion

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
                            drawable = state.previewModel?.rig?.authoredMasksOf(selectedDrawable) ?: selectedDrawable,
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

/**
 * Cubism-style deform-path inspector: curve width/hardness, per-point fold line, and target mesh.
 */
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

        // Per-control-point: fold line (折线) — each path point has its own corner flag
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

@Composable
internal fun InspectorSectionBox(
    title: String,
    content: @Composable () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
            color = colors.textPrimary,
            modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.panelElevated, RoundedCornerShape(4.dp))
                .border(1.dp, colors.border.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            content()
        }
    }
}

/** Generated overrides that did not apply as recorded, localized from their kind and reason codes. */
@Composable
private fun GeneratedOverrideIssueList(issues: List<GeneratedOverrideIssue>, puppet: io.github.psd2live.rig.model.PuppetModel) {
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
                GeneratedOverrideIssueKind.ORPHANED -> tr("inspector.overrides.orphaned", name, key, issue.generator,
                    tr("inspector.overrides.reason.${(issue.reason ?: GeneratedOverrideOrphanReason.MISSING_KEYFORM).wire}"))
            }
            Text(text = text, style = typography.caption.copy(fontSize = 10.5.sp), color = colors.warning)
        }
    }
}

/**
 * Inspector view for ArtMesh (Drawable) - matches Screenshot 1
 */
@Composable
private fun ArtMeshInspector(
    drawable: Drawable,
    allParts: List<Pair<String, String>>,
    allDeformers: List<Pair<String, String>>,
    allDrawables: List<Pair<String, String>>,
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
    state: PSD2LiveState,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    var userDataExpanded by remember { mutableStateOf(false) }
    var clipIdPickerOpen by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // 1. 名称 (Name)
        InspectorFormRow(label = tr("inspector.name")) {
            val nameEdit = "mesh.name.${drawable.id.raw}"
            CompactTextField(
                value = drawable.name,
                onValueChange = { newName ->
                    viewModel.applyRigStructureLive(nameEdit, "rename", "mesh", drawable.id.raw, buildJsonObject { put("name", JsonPrimitive(newName)) })
                },
                onEditEnd = { viewModel.endEditorField(nameEdit) },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 2. ID
        InspectorFormRow(label = tr("inspector.id")) {
            CompactTextField(
                value = drawable.id.raw,
                onValueChange = {},
                enabled = false,
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 3. 部件 (Part)
        InspectorFormRow(label = tr("inspector.part")) {
            val partOptions = listOf("" to tr("inspector.none")) + allParts
            val currentPartId = state.previewModel?.rig?.puppet?.parts?.firstOrNull { part ->
                OrgChild.Drawable(drawable.id) in part.children
            }?.id?.raw ?: ""
            val selectedItem = partOptions.firstOrNull { it.first == currentPartId } ?: partOptions.first()
            CompactDropdown(
                items = partOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextPart = selected.first.takeIf { it.isNotEmpty() }?.let(::PartId)
                    viewModel.applyRigStructure("move", "mesh", drawable.id.raw, buildJsonObject { put("parent_id", nextPart?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 4. 变形器 (Deformer)
        InspectorFormRow(label = tr("inspector.deformer")) {
            val deformerOptions = listOf("" to tr("inspector.none")) + allDeformers
            val selectedItem = deformerOptions.firstOrNull { it.first == (drawable.parentDeformerId?.raw ?: "") }
                ?: deformerOptions.first()
            CompactDropdown(
                items = deformerOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextDeformer = selected.first.takeIf { it.isNotEmpty() }?.let(::DeformerId)
                    viewModel.applyRigStructure("bind", "mesh", drawable.id.raw, buildJsonObject { put("space", JsonPrimitive("canvas")); put("parent_id", nextDeformer?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 5. 剪贴ID (Clip ID) with list picker button and crosshair button
        InspectorFormRow(label = tr("inspector.clipId")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    CompactTextField(
                        value = drawable.maskedBy.joinToString(",") { it.raw },
                        onValueChange = { text ->
                            val ids = text.split(",", " ", ";")
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .map(::DrawableId)
                            viewModel.applyRigStaticNow("mesh", drawable.id.raw, "masked_by" to JsonArray(ids.map { JsonPrimitive(it.raw) }))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        height = 23.dp,
                    )
                }

                // List Button (dropdown)
                Box {
                    ActionButton(
                        onClick = { clipIdPickerOpen = true },
                        tooltip = tr("inspector.selectClipFromList"),
                    ) {
                        ListIcon(color = colors.textPrimary)
                    }
                    val clipCandidates = remember(allDrawables, drawable.id.raw) {
                        allDrawables.filter { it.first != drawable.id.raw }
                    }
                    AppDropdownMenu(
                        expanded = clipIdPickerOpen,
                        onDismissRequest = { clipIdPickerOpen = false },
                        modifier = if (clipCandidates.size > AUTO_MULTI_COLUMN_THRESHOLD) Modifier
                            else Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    ) {
                        if (clipCandidates.size > AUTO_MULTI_COLUMN_THRESHOLD) {
                            CategorizedMenuGrid(
                                columns = distributeMenuColumns(clipCandidates),
                                isSelected = { (dId, _) -> drawable.maskedBy.any { it.raw == dId } },
                                label = { (dId, dName) -> "$dName ($dId)" },
                                onSelect = { (dId, _) ->
                                    val isMask = drawable.maskedBy.any { it.raw == dId }
                                    val nextList = if (isMask) {
                                        drawable.maskedBy.filter { it.raw != dId }
                                    } else {
                                        drawable.maskedBy + DrawableId(dId)
                                    }
                                    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "masked_by" to JsonArray(nextList.map { JsonPrimitive(it.raw) }))
                                    clipIdPickerOpen = false
                                },
                                columnWidth = 176.dp,
                                maxHeight = 420.dp,
                                searchable = clipCandidates.size > 16,
                            )
                        } else {
                            clipCandidates.forEach { (dId, dName) ->
                                val isMask = drawable.maskedBy.any { it.raw == dId }
                                AppMenuItem(text = "$dName ($dId)", isChecked = isMask, onClick = {
                                    val nextList = if (isMask) {
                                        drawable.maskedBy.filter { it.raw != dId }
                                    } else {
                                        drawable.maskedBy + DrawableId(dId)
                                    }
                                    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "masked_by" to JsonArray(nextList.map { JsonPrimitive(it.raw) }))
                                    clipIdPickerOpen = false
                                })
                            }
                        }
                    }
                }

                // Target crosshair Button (pick from canvas)
                ActionButton(
                    onClick = { viewModel.beginClipMaskPick(drawable.id.raw) },
                    tooltip = tr("inspector.pickClipFromCanvas"),
                ) {
                    TargetIcon(color = colors.textPrimary)
                }
            }
        }

        if (drawable.maskedBy.isNotEmpty()) {
            val nameById = remember(allDrawables) { allDrawables.toMap() }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (maskId in drawable.maskedBy) {
                    val chipTint = if (drawable.invertMask) colors.warning else colors.accent
                    Row(
                        modifier = Modifier
                            .background(chipTint.copy(alpha = 0.14f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = nameById[maskId.raw] ?: maskId.raw,
                            style = typography.caption.copy(fontSize = 10.sp),
                            color = chipTint,
                            maxLines = 1,
                        )
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .handCursor()
                                .clickable { viewModel.removeClipMask(drawable.id.raw, maskId.raw) },
                            contentAlignment = Alignment.Center,
                        ) {
                            IconClose(Modifier.size(8.dp), chipTint)
                        }
                    }
                }
            }
        }

        // 6. 反转蒙版 (Invert Mask)
        InspectorFormRow(label = tr("inspector.invertMask")) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CompactCheckbox(
                    checked = drawable.invertMask,
                    onCheckedChange = { inverted ->
                        viewModel.applyRigStaticNow("mesh", drawable.id.raw, "invert_mask" to JsonPrimitive(inverted))
                    },
                )
                Text(
                    text = tr(
                        if (drawable.maskedBy.isEmpty()) "inspector.invertMaskHintEmpty"
                        else if (drawable.invertMask) "canvas.hierarchy.maskModeInvert"
                        else "canvas.hierarchy.maskModeNormal",
                    ),
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = if (drawable.maskedBy.isNotEmpty() && drawable.invertMask) colors.warning else colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 7. 绘制顺序 (Draw Order)
        InspectorFormRow(label = tr("inspector.drawOrder")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CompactNumberSpinner(
                    value = (state.drawOrderOverrides[state.previewModel?.rig?.ownLayerIdByDrawableId?.get(drawable.id.raw)]
                        ?: state.drawOrderOverrides[drawable.id.raw] ?: drawable.drawOrder).toDouble(),
                    onValueChange = { order ->
                        viewModel.beginEditorField("mesh.draw_order.${drawable.id.raw}")
                        viewModel.setLayerDrawOrder(drawable.id.raw, order.toFloat())
                    },
                    onEditEnd = { viewModel.endEditorField("mesh.draw_order.${drawable.id.raw}") },
                    modifier = Modifier.weight(1f),
                    min = 0.0,
                    max = 1000.0,
                    step = 1.0,
                    decimals = 0,
                    height = 23.dp,
                )
            }
        }

        val referenceTarget = state.previewModel?.rig?.layerIdByDrawableId?.get(drawable.id.raw)
            ?.takeIf { it in state.layout.referenceLayerIds }?.let { io.github.psd2live.ui.state.ReferenceTarget.Layer(it) }
        InspectorOpacityRow(drawable.opacity, "mesh", drawable.id.raw, viewModel, referenceTarget)

        // 9. 正片叠底色 (Multiply Color)
        InspectorColorRow(
            label = tr("inspector.multiplyColor"),
            colorRgb = drawable.multiplyColor,
            defaultColor = ColorRgb.MultiplyIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("mesh.multiply_color.${drawable.id.raw}", "mesh", drawable.id.raw, "multiply_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("mesh.multiply_color.${drawable.id.raw}") },
        )

        // 10. 屏幕色 (Screen Color)
        InspectorColorRow(
            label = tr("inspector.screenColor"),
            colorRgb = drawable.screenColor,
            defaultColor = ColorRgb.ScreenIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("mesh.screen_color.${drawable.id.raw}", "mesh", drawable.id.raw, "screen_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("mesh.screen_color.${drawable.id.raw}") },
        )

        // 11. 混合模式 (Blend Mode)
        InspectorFormRow(label = tr("inspector.blendMode")) {
            val modeItems = listOf(
                BlendMode.Normal to tr("inspector.blendMode.normal"),
                BlendMode.Multiply to tr("inspector.blendMode.multiply"),
                BlendMode.Additive to tr("inspector.blendMode.additive"),
            )
            val currentMode = modeItems.firstOrNull {
                it.first == drawable.blendMode ||
                (drawable.blendMode == BlendMode.MultiplyPremultiplied && it.first == BlendMode.Multiply) ||
                (drawable.blendMode == BlendMode.AdditivePremultiplied && it.first == BlendMode.Additive)
            } ?: modeItems.first()

            CompactDropdown(
                items = modeItems,
                selectedItem = currentMode,
                onItemSelected = { selected ->
                    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "blend_mode" to JsonPrimitive(selected.first.name))
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 12. 剔除 (Culling)
        InspectorFormRow(label = tr("inspector.culling")) {
            CompactCheckbox(
                checked = drawable.culling,
                onCheckedChange = { culled ->
                    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "culling" to JsonPrimitive(culled))
                },
            )
        }

        // 13. 用户数据 (User Data)
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .clickable { userDataExpanded = !userDataExpanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconChevron(
                    expanded = userDataExpanded,
                    modifier = Modifier.size(12.dp),
                    tint = colors.textMuted,
                )
                Text(
                    text = tr("inspector.userData"),
                    style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = colors.textPrimary,
                )
            }

            AnimatedVisibility(
                visible = userDataExpanded,
                enter = expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)) + fadeIn(tween(Motion.Fade)),
                exit = shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)) + fadeOut(tween(Motion.Instant)),
            ) {
                CompactTextField(
                    value = drawable.userData,
                    onValueChange = {
                        viewModel.applyRigStaticLive(
                            "mesh.user_data.${drawable.id.raw}",
                            "mesh",
                            drawable.id.raw,
                            "user_data" to JsonPrimitive(it),
                        )
                    },
                    onEditEnd = { viewModel.endEditorField("mesh.user_data.${drawable.id.raw}") },
                    placeholder = tr("inspector.userDataPlaceholder"),
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, bottom = 4.dp),
                    height = 23.dp,
                )
            }
        }

        // 13b. 判定区域 (Hit Area)
        HitAreaInspectorRows(drawable, state, viewModel)

        // 13c. 变形影响源 (Deform Influences) & 表面切片 (Surface Slices)
        state.previewModel?.rig?.puppet?.let { puppet ->
            DeformInfluencesInspectorSection(drawable = drawable, puppet = puppet, editor = editor)
            val slices = puppet.surfaceSlices.filter { it.meshId == drawable.id }
            if (slices.isNotEmpty()) {
                SurfaceSlicesInspectorSection(slices = slices, hostName = drawable.name)
            }
        }

        // 14. 顶点信息 (Vertex Info X, Y)
        VertexInfoRows(editor = editor)
    }
}

@Composable
private fun DeformInfluencesInspectorSection(
    drawable: Drawable,
    puppet: io.github.psd2live.rig.model.PuppetModel,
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
                            io.github.psd2live.ui.WeightBindingSourceKind.BONE,
                            src.boneId.raw,
                            puppet.bones.firstOrNull { it.id == src.boneId }?.name ?: src.boneId.raw,
                        )
                        is InfluenceSource.DeformerChain -> Triple(
                            io.github.psd2live.ui.WeightBindingSourceKind.DEFORMER_CHAIN,
                            src.deformerId?.raw,
                            src.deformerId?.let { id -> puppet.deformers.firstOrNull { it.id == id }?.name ?: id.raw }
                                ?: tr("editor.weightBinding.canvasRoot"),
                        )
                    }
                    val weightedCount = infl.weights.count { kotlin.math.abs(it) > 1e-5f }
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
                    sourceKind = if (puppet.bones.isNotEmpty()) io.github.psd2live.ui.WeightBindingSourceKind.BONE
                        else io.github.psd2live.ui.WeightBindingSourceKind.DEFORMER_CHAIN,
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
private fun SurfaceSlicesInspectorSection(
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
    puppet: io.github.psd2live.rig.model.PuppetModel,
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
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
                                        sourceKind = io.github.psd2live.ui.WeightBindingSourceKind.BONE,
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

/**
 * Inspector view for Warp Deformer - matches Screenshot 2
 */
@Composable
private fun WarpDeformerInspector(
    warp: Deformer.Warp,
    allParts: List<Pair<String, String>>,
    allDeformers: List<Pair<String, String>>,
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current

    val bezierCols = editor.warpBezierDivisions[warp.id.raw]?.second ?: 2
    val bezierRows = editor.warpBezierDivisions[warp.id.raw]?.first ?: 2

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // 1. 名称 (Name)
        InspectorFormRow(label = tr("inspector.name")) {
            CompactTextField(
                value = warp.name,
                onValueChange = { newName ->
                    viewModel.applyRigStructureLive("warp.name.${warp.id.raw}", "rename", "warp", warp.id.raw, buildJsonObject { put("name", JsonPrimitive(newName)) })
                },
                onEditEnd = { viewModel.endEditorField("warp.name.${warp.id.raw}") },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 2. ID
        InspectorFormRow(label = tr("inspector.id")) {
            CompactTextField(
                value = warp.id.raw,
                onValueChange = {},
                enabled = false,
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 3. 部件 (Part)
        InspectorFormRow(label = tr("inspector.part")) {
            val partOptions = listOf("" to tr("inspector.none")) + allParts
            val selectedItem = partOptions.firstOrNull { it.first == (warp.partId?.raw ?: "") }
                ?: partOptions.first()
            CompactDropdown(
                items = partOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextPart = selected.first.takeIf { it.isNotEmpty() }?.let(::PartId)
                    viewModel.applyRigStructure("part", "warp", warp.id.raw, buildJsonObject { put("part_id", nextPart?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        // 4. 变形器 (Parent Deformer)
        InspectorFormRow(label = tr("inspector.deformer")) {
            val deformerOptions = listOf("" to tr("inspector.none")) + allDeformers.filter { it.first != warp.id.raw }
            val selectedItem = deformerOptions.firstOrNull { it.first == (warp.parent?.raw ?: "") }
                ?: deformerOptions.first()
            CompactDropdown(
                items = deformerOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextParent = selected.first.takeIf { it.isNotEmpty() }?.let(::DeformerId)
                    viewModel.applyRigStructure("move", "warp", warp.id.raw, buildJsonObject { put("space", JsonPrimitive("local")); put("parent_id", nextParent?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        InspectorOpacityRow(warp.opacity, "warp", warp.id.raw, viewModel)

        // 6. 正片叠底色 (Multiply Color)
        InspectorColorRow(
            label = tr("inspector.multiplyColor"),
            colorRgb = warp.multiplyColor,
            defaultColor = ColorRgb.MultiplyIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("warp.multiply_color.${warp.id.raw}", "warp", warp.id.raw, "multiply_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("warp.multiply_color.${warp.id.raw}") },
        )

        // 7. 屏幕色 (Screen Color)
        InspectorColorRow(
            label = tr("inspector.screenColor"),
            colorRgb = warp.screenColor,
            defaultColor = ColorRgb.ScreenIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("warp.screen_color.${warp.id.raw}", "warp", warp.id.raw, "screen_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("warp.screen_color.${warp.id.raw}") },
        )

        // 8. 转换的分裂数量 (Conversion Division: cols x rows)
        InspectorFormRow(label = tr("inspector.conversionDivision")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CompactNumberSpinner(
                    value = warp.columns.toDouble(),
                    onValueChange = { nextCols ->
                        val cols = nextCols.toInt().coerceIn(1, 32)
                        viewModel.applyWarpControlField("warp.columns.${warp.id.raw}", "warp_set_topology", buildJsonObject {
                            put("target", "warp:${warp.id.raw}"); put("rows", warp.rows); put("columns", cols)
                        })
                    },
                    onEditEnd = { viewModel.endWarpControlField("warp.columns.${warp.id.raw}") },
                    modifier = Modifier.weight(1f),
                    min = 1.0,
                    max = 32.0,
                    step = 1.0,
                    decimals = 0,
                    height = 23.dp,
                )
                Text("x", fontSize = 11.sp, color = colors.textMuted)
                CompactNumberSpinner(
                    value = warp.rows.toDouble(),
                    onValueChange = { nextRows ->
                        val rows = nextRows.toInt().coerceIn(1, 32)
                        viewModel.applyWarpControlField("warp.rows.${warp.id.raw}", "warp_set_topology", buildJsonObject {
                            put("target", "warp:${warp.id.raw}"); put("rows", rows); put("columns", warp.columns)
                        })
                    },
                    onEditEnd = { viewModel.endWarpControlField("warp.rows.${warp.id.raw}") },
                    modifier = Modifier.weight(1f),
                    min = 1.0,
                    max = 32.0,
                    step = 1.0,
                    decimals = 0,
                    height = 23.dp,
                )
                Text(tr("inspector.dimensionHint"), fontSize = 10.sp, color = colors.textMuted)
            }
        }

        // 9. <编辑级别设置> (Edit Level Settings Header)
        Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tr("inspector.editLevelSettings"),
                style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                color = colors.textPrimary,
            )
        }

        // 10. 贝塞尔分割数 (Bezier Division)
        InspectorFormRow(label = tr("inspector.bezierDivision")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CompactNumberSpinner(
                    value = bezierCols.toDouble(),
                    onValueChange = {
                        val next = it.toInt().coerceIn(1, 16)
                        editor.setBezierDivisionsLive("warp.bezier.columns.${warp.id.raw}", bezierRows, next)
                    },
                    onEditEnd = { viewModel.endWarpControlField("warp.bezier.columns.${warp.id.raw}") },
                    modifier = Modifier.weight(1f),
                    min = 1.0,
                    max = 16.0,
                    step = 1.0,
                    decimals = 0,
                    height = 23.dp,
                )
                Text("x", fontSize = 11.sp, color = colors.textMuted)
                CompactNumberSpinner(
                    value = bezierRows.toDouble(),
                    onValueChange = {
                        val next = it.toInt().coerceIn(1, 16)
                        editor.setBezierDivisionsLive("warp.bezier.rows.${warp.id.raw}", next, bezierCols)
                    },
                    onEditEnd = { viewModel.endWarpControlField("warp.bezier.rows.${warp.id.raw}") },
                    modifier = Modifier.weight(1f),
                    min = 1.0,
                    max = 16.0,
                    step = 1.0,
                    decimals = 0,
                    height = 23.dp,
                )
                Text(tr("inspector.dimensionHint"), fontSize = 10.sp, color = colors.textMuted)
            }
        }

        // Reset Bezier control points to smooth handles fitted to the current lattice.
        Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp)) {
            Spacer(Modifier.width(88.dp))
            CompactButton(
                text = tr("inspector.resetBezier"),
                onClick = editor::resetBezierControlPoints,
                enabled = editor.editable && !editor.busy,
                modifier = Modifier.fillMaxWidth(),
                height = 24.dp,
            )
        }

        // 顶点信息 (Vertex Info X, Y)
        VertexInfoRows(editor = editor)

        // 变形器转换(3.2方法) (isQuadTransform)
        InspectorFormRow(label = tr("inspector.quadTransform")) {
            CompactCheckbox(
                checked = warp.isQuadTransform,
                onCheckedChange = { quad ->
                    viewModel.applyRigStaticNow("warp", warp.id.raw, "quad" to JsonPrimitive(quad))
                },
            )
        }
    }
}

/**
 * Inspector view for Rotation Deformer
 */
@Composable
private fun RotationDeformerInspector(
    rotation: Deformer.Rotation,
    allParts: List<Pair<String, String>>,
    allDeformers: List<Pair<String, String>>,
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        InspectorFormRow(label = tr("inspector.name")) {
            CompactTextField(
                value = rotation.name,
                onValueChange = { newName ->
                    viewModel.applyRigStructureLive("rotation.name.${rotation.id.raw}", "rename", "rotation", rotation.id.raw, buildJsonObject { put("name", JsonPrimitive(newName)) })
                },
                onEditEnd = { viewModel.endEditorField("rotation.name.${rotation.id.raw}") },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        InspectorFormRow(label = tr("inspector.id")) {
            CompactTextField(
                value = rotation.id.raw,
                onValueChange = {},
                enabled = false,
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        InspectorFormRow(label = tr("inspector.part")) {
            val partOptions = listOf("" to tr("inspector.none")) + allParts
            val selectedItem = partOptions.firstOrNull { it.first == (rotation.partId?.raw ?: "") }
                ?: partOptions.first()
            CompactDropdown(
                items = partOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextPart = selected.first.takeIf { it.isNotEmpty() }?.let(::PartId)
                    viewModel.applyRigStructure("part", "rotation", rotation.id.raw, buildJsonObject { put("part_id", nextPart?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        InspectorFormRow(label = tr("inspector.deformer")) {
            val deformerOptions = listOf("" to tr("inspector.none")) + allDeformers.filter { it.first != rotation.id.raw }
            val selectedItem = deformerOptions.firstOrNull { it.first == (rotation.parent?.raw ?: "") }
                ?: deformerOptions.first()
            CompactDropdown(
                items = deformerOptions,
                selectedItem = selectedItem,
                onItemSelected = { selected ->
                    val nextParent = selected.first.takeIf { it.isNotEmpty() }?.let(::DeformerId)
                    viewModel.applyRigStructure("move", "rotation", rotation.id.raw, buildJsonObject { put("space", JsonPrimitive("local")); put("parent_id", nextParent?.raw?.let(::JsonPrimitive) ?: JsonNull) })
                },
                itemLabel = { it.second },
                modifier = Modifier.fillMaxWidth(),
                height = 23.dp,
            )
        }

        InspectorOpacityRow(rotation.opacity, "rotation", rotation.id.raw, viewModel)

        InspectorColorRow(
            label = tr("inspector.multiplyColor"),
            colorRgb = rotation.multiplyColor,
            defaultColor = ColorRgb.MultiplyIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("rotation.multiply_color.${rotation.id.raw}", "rotation", rotation.id.raw, "multiply_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("rotation.multiply_color.${rotation.id.raw}") },
        )

        InspectorColorRow(
            label = tr("inspector.screenColor"),
            colorRgb = rotation.screenColor,
            defaultColor = ColorRgb.ScreenIdentity,
            onColorChanged = { newColor ->
                viewModel.applyRigStaticLive("rotation.screen_color.${rotation.id.raw}", "rotation", rotation.id.raw, "screen_color" to newColor.toJsonArray())
            },
            onEditEnd = { viewModel.endEditorField("rotation.screen_color.${rotation.id.raw}") },
        )

        VertexInfoRows(editor = editor)
    }
}

/**
 * Standard Form Row layout: right-aligned label on left, input controls on right
 */
@Composable
internal fun InspectorFormRow(
    label: String,
    modifier: Modifier = Modifier,
    /** Sections of longer labels widen the column; inspectors keep the default. */
    labelWidth: androidx.compose.ui.unit.Dp = 88.dp,
    content: @Composable () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = typography.caption.copy(fontSize = 11.sp),
            color = colors.textPrimary,
            textAlign = TextAlign.End,
            modifier = Modifier.width(labelWidth).padding(end = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            content()
        }
    }
}

/** A line of explanation under inspector rows, in the caption style; [warning] marks something to act on. */
@Composable
internal fun InspectorHint(text: String, modifier: Modifier = Modifier, warning: Boolean = false) {
    val colors = LocalToolColors.current
    Text(text, style = LocalToolTypography.current.caption, color = if (warning) colors.warning else colors.textMuted,
        modifier = modifier.padding(start = 4.dp))
}

/**
 * Color Row matching screenshots: Rectangular swatch preview + Hex text + Reset button
 */
@Composable
private fun InspectorColorRow(
    label: String,
    colorRgb: ColorRgb,
    defaultColor: ColorRgb,
    onColorChanged: (ColorRgb) -> Unit,
    /** The picker popup and the hex field share one session: it ends when both are done with. */
    onEditStart: () -> Unit = {},
    onEditEnd: () -> Unit = {},
) {
    val colors = LocalToolColors.current
    val density = LocalDensity.current
    var colorPickerOpen by remember { mutableStateOf(false) }
    // Opening the popup starts a colour session and dismissing it ends one, so a drag across the picker
    // records the colour the user settled on rather than one node per sample. The first composition sees
    // `false` and ends a session that was never open, which is a no-op.
    LaunchedEffect(colorPickerOpen) { if (colorPickerOpen) onEditStart() else onEditEnd() }

    val intColor = colorRgbToInt(colorRgb)
    val hexString = colorRgbToHex(colorRgb)
    var hexInput by remember(hexString) { mutableStateOf(hexString) }

    InspectorFormRow(label = label) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Rectangle Color Swatch (Click to open color picker popup)
            Box {
                Box(
                    modifier = Modifier
                        .size(width = 28.dp, height = 21.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(intColor))
                        .border(1.dp, colors.border, RoundedCornerShape(2.dp))
                        .clickable { colorPickerOpen = true }
                        .handCursor()
                )

                if (colorPickerOpen) {
                    Popup(
                        alignment = Alignment.TopEnd,
                        offset = IntOffset(0, with(density) { 26.dp.roundToPx() }),
                        onDismissRequest = { colorPickerOpen = false },
                        properties = PopupProperties(focusable = true),
                    ) {
                        ColorPickerPopupContent(
                            initialColor = intColor,
                            sampledColor = null,
                            onColorChanged = { newInt ->
                                onColorChanged(intToColorRgb(newInt))
                            },
                            onDismiss = { colorPickerOpen = false },
                        )
                    }
                }
            }

            // Hex Text Input
            CompactTextField(
                value = hexInput,
                onValueChange = { nextHex ->
                    hexInput = nextHex
                    parseHexToColorRgb(nextHex)?.let(onColorChanged)
                },
                onEditEnd = onEditEnd,
                modifier = Modifier.weight(1f),
                height = 23.dp,
            )

            // Undo / Reset Button (Circular arrow icon)
            ActionButton(
                onClick = { onColorChanged(defaultColor) },
                tooltip = tr("editor.reset"),
            ) {
                IconReset(modifier = Modifier.size(12.dp), tint = colors.textMuted)
            }
        }
    }
}

/**
 * 顶点信息 (Vertex Info X, Y)
 */
@Composable
private fun VertexInfoRows(editor: CanvasEditor) {
    val target = editor.target()
    val chosenIndex = editor.vertices.firstOrNull()
    val coords = remember(target, chosenIndex, editor.vertices) {
        if (target != null && chosenIndex != null && chosenIndex * 2 + 1 < target.geometry.points.size) {
            val px = target.geometry.points[chosenIndex * 2]
            val py = target.geometry.points[chosenIndex * 2 + 1]
            String.format("%.1f", px) to String.format("%.1f", py)
        } else {
            "-" to "-"
        }
    }

    InspectorFormRow(label = "${tr("inspector.vertexInfo")} X:") {
        CompactTextField(
            value = coords.first,
            onValueChange = {},
            enabled = false,
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }

    InspectorFormRow(label = "Y:") {
        CompactTextField(
            value = coords.second,
            onValueChange = {},
            enabled = false,
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }
}

/**
 * Compact icon action button
 */
@Composable
private fun ActionButton(
    onClick: () -> Unit,
    tooltip: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LocalToolColors.current
    Box(
        modifier = modifier
            .size(23.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(colors.panelElevated)
            .border(1.dp, colors.border, RoundedCornerShape(3.dp))
            .clickable(onClick = onClick)
            .handCursor(),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/** A list: pick the clip ID from the known ones. */
@Composable
private fun ListIcon(color: Color, modifier: Modifier = Modifier.size(13.dp)) = GridIcon(modifier, color) {
    for (y in floatArrayOf(4.6f, 9f, 13.4f)) {
        dot(3.4f, y, 1.3f)
        line(6.6f, y, 15.2f, y)
    }
}

/** A crosshair: pick the clip ID on the canvas. */
@Composable
private fun TargetIcon(color: Color, modifier: Modifier = Modifier.size(13.dp)) = GridIcon(modifier, color) {
    ring(9f, 9f, 5.6f)
    line(9f, 1.6f, 9f, 5.4f)
    line(9f, 12.6f, 9f, 16.4f)
    line(1.6f, 9f, 5.4f, 9f)
    line(12.6f, 9f, 16.4f, 9f)
    dot(9f, 9f, 1.2f)
}

// Helpers for Color conversion
private fun colorRgbToInt(rgb: ColorRgb): Int {
    val r = (rgb.red.coerceIn(0f, 1f) * 255f).roundToInt()
    val g = (rgb.green.coerceIn(0f, 1f) * 255f).roundToInt()
    val b = (rgb.blue.coerceIn(0f, 1f) * 255f).roundToInt()
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

private fun colorRgbToHex(rgb: ColorRgb): String {
    val r = (rgb.red.coerceIn(0f, 1f) * 255f).roundToInt()
    val g = (rgb.green.coerceIn(0f, 1f) * 255f).roundToInt()
    val b = (rgb.blue.coerceIn(0f, 1f) * 255f).roundToInt()
    return String.format("#%02X%02X%02X", r, g, b)
}

private fun intToColorRgb(intColor: Int): ColorRgb {
    val r = ((intColor shr 16) and 0xFF) / 255f
    val g = ((intColor shr 8) and 0xFF) / 255f
    val b = (intColor and 0xFF) / 255f
    return ColorRgb(r, g, b)
}

private fun parseHexToColorRgb(hex: String): ColorRgb? {
    val clean = hex.trim().removePrefix("#")
    if (clean.length != 6) return null
    val rgb = clean.toIntOrNull(16) ?: return null
    val r = ((rgb shr 16) and 0xFF) / 255f
    val g = ((rgb shr 8) and 0xFF) / 255f
    val b = (rgb and 0xFF) / 255f
    return ColorRgb(r, g, b)
}


/** A colour as the `static` action takes it: three 0..1 channels. */
private fun ColorRgb.toJsonArray() =
    JsonArray(listOf(JsonPrimitive(red), JsonPrimitive(green), JsonPrimitive(blue)))

/** The same continuous opacity control for meshes, deformers and reference layers. */
@Composable
private fun InspectorOpacityRow(value: Float, kind: String, id: String, viewModel: PSD2LiveViewModel,
                                reference: io.github.psd2live.ui.state.ReferenceTarget.Layer? = null) {
    val draft by viewModel.referenceOpacityDraft.collectAsState()
    val opacity = draft?.takeIf { it.target == reference }?.opacity ?: value
    val token = "$kind.opacity.$id"
    InspectorFormRow(label = tr("inspector.opacity")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            io.github.psd2live.ui.components.CompactSlider(opacity, { next ->
                if (reference != null) viewModel.previewReferenceOpacity(reference, next)
                else viewModel.applyRigStaticLive(token, kind, id, "opacity" to JsonPrimitive(next))
            }, onValueChangeFinished = {
                if (reference != null) viewModel.commitReferenceOpacity(reference,
                    viewModel.referenceOpacityDraft.value?.takeIf { it.target == reference }?.opacity ?: opacity)
                else viewModel.endEditorField(token)
            }, modifier = Modifier.weight(1f), height = 23.dp)
            Text("${kotlin.math.round(opacity * 100).toInt()}%", color = LocalToolColors.current.textPrimary,
                style = LocalToolTypography.current.monoSmall, textAlign = TextAlign.End, modifier = Modifier.width(36.dp))
        }
    }
}
