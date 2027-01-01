/** Shared inspector forms for ArtMesh drawables, warp deformers, and rotation deformers. */
package io.github.psd2live.ui.views

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.BlendMode
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.rig.model.Deformer
import io.github.psd2live.rig.model.DeformerId
import io.github.psd2live.rig.model.Drawable
import io.github.psd2live.rig.model.DrawableId
import io.github.psd2live.rig.model.OrgChild
import io.github.psd2live.rig.model.PartId
import io.github.psd2live.ui.CanvasEditor
import io.github.psd2live.ui.components.AUTO_MULTI_COLUMN_THRESHOLD
import io.github.psd2live.ui.components.AppDropdownMenu
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.CategorizedMenuGrid
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactDropdown
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.distributeMenuColumns
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Shared name, ID, part, and parent-deformer rows used by ArtMesh, warp, and rotation inspectors. */
@Composable
private fun InspectorIdentityAndParentRows(
    kind: String,
    id: String,
    name: String,
    currentPartId: String,
    currentParentDeformerId: String,
    allParts: List<Pair<String, String>>,
    allDeformers: List<Pair<String, String>>,
    partAction: String,
    partField: String,
    parentAction: String,
    parentSpace: String,
    viewModel: PSD2LiveViewModel,
) {
    InspectorFormRow(label = tr("inspector.name")) {
        val nameEdit = "$kind.name.$id"
        CompactTextField(
            value = name,
            onValueChange = { newName ->
                viewModel.applyRigStructureLive(
                    nameEdit,
                    "rename",
                    kind,
                    id,
                    buildJsonObject { put("name", JsonPrimitive(newName)) },
                )
            },
            onEditEnd = { viewModel.endEditorField(nameEdit) },
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }

    InspectorFormRow(label = tr("inspector.id")) {
        CompactTextField(
            value = id,
            onValueChange = {},
            enabled = false,
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }

    InspectorFormRow(label = tr("inspector.part")) {
        val partOptions = listOf("" to tr("inspector.none")) + allParts
        val selectedItem = partOptions.firstOrNull { it.first == currentPartId } ?: partOptions.first()
        CompactDropdown(
            items = partOptions,
            selectedItem = selectedItem,
            onItemSelected = { selected ->
                val nextPart = selected.first.takeIf { it.isNotEmpty() }?.let(::PartId)
                viewModel.applyRigStructure(
                    partAction,
                    kind,
                    id,
                    buildJsonObject { put(partField, nextPart?.raw?.let(::JsonPrimitive) ?: JsonNull) },
                )
            },
            itemLabel = { it.second },
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }

    InspectorFormRow(label = tr("inspector.deformer")) {
        val deformerOptions = listOf("" to tr("inspector.none")) + allDeformers.filter { it.first != id }
        val selectedItem = deformerOptions.firstOrNull { it.first == currentParentDeformerId } ?: deformerOptions.first()
        CompactDropdown(
            items = deformerOptions,
            selectedItem = selectedItem,
            onItemSelected = { selected ->
                val nextParent = selected.first.takeIf { it.isNotEmpty() }?.let(::DeformerId)
                viewModel.applyRigStructure(
                    parentAction,
                    kind,
                    id,
                    buildJsonObject {
                        put("space", JsonPrimitive(parentSpace))
                        put("parent_id", nextParent?.raw?.let(::JsonPrimitive) ?: JsonNull)
                    },
                )
            },
            itemLabel = { it.second },
            modifier = Modifier.fillMaxWidth(),
            height = 23.dp,
        )
    }
}

/** Shared multiply-color and screen-color rows for drawables and deformers. */
@Composable
private fun InspectorColorPairRows(
    kind: String,
    id: String,
    multiplyColor: ColorRgb,
    screenColor: ColorRgb,
    viewModel: PSD2LiveViewModel,
) {
    InspectorColorRow(
        label = tr("inspector.multiplyColor"),
        colorRgb = multiplyColor,
        defaultColor = ColorRgb.MultiplyIdentity,
        onColorChanged = { newColor ->
            viewModel.applyRigStaticLive("$kind.multiply_color.$id", kind, id, "multiply_color" to newColor.toJsonArray())
        },
        onEditEnd = { viewModel.endEditorField("$kind.multiply_color.$id") },
    )

    InspectorColorRow(
        label = tr("inspector.screenColor"),
        colorRgb = screenColor,
        defaultColor = ColorRgb.ScreenIdentity,
        onColorChanged = { newColor ->
            viewModel.applyRigStaticLive("$kind.screen_color.$id", kind, id, "screen_color" to newColor.toJsonArray())
        },
        onEditEnd = { viewModel.endEditorField("$kind.screen_color.$id") },
    )
}

/** Shared two-spinner `cols x rows` dimension row for warp topology and Bezier divisions. */
@Composable
private fun InspectorDimensionRow(
    label: String,
    cols: Int,
    rows: Int,
    max: Double,
    onColsChange: (Int) -> Unit,
    onColsEditEnd: () -> Unit,
    onRowsChange: (Int) -> Unit,
    onRowsEditEnd: () -> Unit,
) {
    val colors = LocalToolColors.current
    val maxInt = max.toInt()
    InspectorFormRow(label = label) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CompactNumberSpinner(
                value = cols.toDouble(),
                onValueChange = { onColsChange(it.toInt().coerceIn(1, maxInt)) },
                onEditEnd = onColsEditEnd,
                modifier = Modifier.weight(1f),
                min = 1.0,
                max = max,
                step = 1.0,
                decimals = 0,
                height = 23.dp,
            )
            Text("x", fontSize = 11.sp, color = colors.textMuted)
            CompactNumberSpinner(
                value = rows.toDouble(),
                onValueChange = { onRowsChange(it.toInt().coerceIn(1, maxInt)) },
                onEditEnd = onRowsEditEnd,
                modifier = Modifier.weight(1f),
                min = 1.0,
                max = max,
                step = 1.0,
                decimals = 0,
                height = 23.dp,
            )
            Text(tr("inspector.dimensionHint"), fontSize = 10.sp, color = colors.textMuted)
        }
    }
}

/** Read-only X/Y coordinate readout for the first selected vertex in the canvas editor. */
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

/** Inspector view for ArtMesh (Drawable). */
@Composable
internal fun ArtMeshInspector(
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
    val currentPartId = state.previewModel?.rig?.puppet?.parts?.firstOrNull { part ->
        OrgChild.Drawable(drawable.id) in part.children
    }?.id?.raw ?: ""

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        InspectorIdentityAndParentRows(
            kind = "mesh",
            id = drawable.id.raw,
            name = drawable.name,
            currentPartId = currentPartId,
            currentParentDeformerId = drawable.parentDeformerId?.raw ?: "",
            allParts = allParts,
            allDeformers = allDeformers,
            partAction = "move",
            partField = "parent_id",
            parentAction = "bind",
            parentSpace = "canvas",
            viewModel = viewModel,
        )

        // Clip ID with list picker button and canvas crosshair button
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
                                    toggleClipMask(drawable, dId, viewModel)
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
                                    toggleClipMask(drawable, dId, viewModel)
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

        // Invert Mask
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

        // Draw Order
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
            ?.takeIf { it in state.layout.referenceLayerIds }?.let { ReferenceTarget.Layer(it) }
        InspectorOpacityRow(drawable.opacity, "mesh", drawable.id.raw, viewModel, referenceTarget)

        InspectorColorPairRows(
            kind = "mesh",
            id = drawable.id.raw,
            multiplyColor = drawable.multiplyColor,
            screenColor = drawable.screenColor,
            viewModel = viewModel,
        )

        // Blend Mode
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

        // Culling
        InspectorFormRow(label = tr("inspector.culling")) {
            CompactCheckbox(
                checked = drawable.culling,
                onCheckedChange = { culled ->
                    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "culling" to JsonPrimitive(culled))
                },
            )
        }

        // User Data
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

        // Hit Area
        HitAreaInspectorRows(drawable, state, viewModel)

        // Deform Influences & Surface Slices
        state.previewModel?.rig?.puppet?.let { puppet ->
            DeformInfluencesInspectorSection(drawable = drawable, puppet = puppet, editor = editor)
            val slices = puppet.surfaceSlices.filter { it.meshId == drawable.id }
            if (slices.isNotEmpty()) {
                SurfaceSlicesInspectorSection(slices = slices, hostName = drawable.name)
            }
        }

        VertexInfoRows(editor = editor)
    }
}

private fun toggleClipMask(drawable: Drawable, targetDrawableId: String, viewModel: PSD2LiveViewModel) {
    val isMask = drawable.maskedBy.any { it.raw == targetDrawableId }
    val nextList = if (isMask) {
        drawable.maskedBy.filter { it.raw != targetDrawableId }
    } else {
        drawable.maskedBy + DrawableId(targetDrawableId)
    }
    viewModel.applyRigStaticNow("mesh", drawable.id.raw, "masked_by" to JsonArray(nextList.map { JsonPrimitive(it.raw) }))
}

/** Inspector view for Warp Deformer. */
@Composable
internal fun WarpDeformerInspector(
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
        InspectorIdentityAndParentRows(
            kind = "warp",
            id = warp.id.raw,
            name = warp.name,
            currentPartId = warp.partId?.raw ?: "",
            currentParentDeformerId = warp.parent?.raw ?: "",
            allParts = allParts,
            allDeformers = allDeformers,
            partAction = "part",
            partField = "part_id",
            parentAction = "move",
            parentSpace = "local",
            viewModel = viewModel,
        )

        InspectorOpacityRow(warp.opacity, "warp", warp.id.raw, viewModel)

        InspectorColorPairRows(
            kind = "warp",
            id = warp.id.raw,
            multiplyColor = warp.multiplyColor,
            screenColor = warp.screenColor,
            viewModel = viewModel,
        )

        InspectorDimensionRow(
            label = tr("inspector.conversionDivision"),
            cols = warp.columns,
            rows = warp.rows,
            max = 32.0,
            onColsChange = { cols ->
                viewModel.applyWarpControlField(
                    "warp.columns.${warp.id.raw}",
                    "warp_set_topology",
                    buildJsonObject {
                        put("target", "warp:${warp.id.raw}")
                        put("rows", warp.rows)
                        put("columns", cols)
                    },
                )
            },
            onColsEditEnd = { viewModel.endWarpControlField("warp.columns.${warp.id.raw}") },
            onRowsChange = { rows ->
                viewModel.applyWarpControlField(
                    "warp.rows.${warp.id.raw}",
                    "warp_set_topology",
                    buildJsonObject {
                        put("target", "warp:${warp.id.raw}")
                        put("rows", rows)
                        put("columns", warp.columns)
                    },
                )
            },
            onRowsEditEnd = { viewModel.endWarpControlField("warp.rows.${warp.id.raw}") },
        )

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

        InspectorDimensionRow(
            label = tr("inspector.bezierDivision"),
            cols = bezierCols,
            rows = bezierRows,
            max = 16.0,
            onColsChange = { next ->
                editor.setBezierDivisionsLive("warp.bezier.columns.${warp.id.raw}", bezierRows, next)
            },
            onColsEditEnd = { viewModel.endWarpControlField("warp.bezier.columns.${warp.id.raw}") },
            onRowsChange = { next ->
                editor.setBezierDivisionsLive("warp.bezier.rows.${warp.id.raw}", next, bezierCols)
            },
            onRowsEditEnd = { viewModel.endWarpControlField("warp.bezier.rows.${warp.id.raw}") },
        )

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

        VertexInfoRows(editor = editor)

        // Quad transform (3.2 method)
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

/** Inspector view for Rotation Deformer. */
@Composable
internal fun RotationDeformerInspector(
    rotation: Deformer.Rotation,
    allParts: List<Pair<String, String>>,
    allDeformers: List<Pair<String, String>>,
    editor: CanvasEditor,
    viewModel: PSD2LiveViewModel,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        InspectorIdentityAndParentRows(
            kind = "rotation",
            id = rotation.id.raw,
            name = rotation.name,
            currentPartId = rotation.partId?.raw ?: "",
            currentParentDeformerId = rotation.parent?.raw ?: "",
            allParts = allParts,
            allDeformers = allDeformers,
            partAction = "part",
            partField = "part_id",
            parentAction = "move",
            parentSpace = "local",
            viewModel = viewModel,
        )

        InspectorOpacityRow(rotation.opacity, "rotation", rotation.id.raw, viewModel)

        InspectorColorPairRows(
            kind = "rotation",
            id = rotation.id.raw,
            multiplyColor = rotation.multiplyColor,
            screenColor = rotation.screenColor,
            viewModel = viewModel,
        )

        VertexInfoRows(editor = editor)
    }
}
