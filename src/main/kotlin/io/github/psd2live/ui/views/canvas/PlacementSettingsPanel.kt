/** Floating settings panel for configuring warp, rotation, or path deformer placement on the canvas. */
package io.github.psd2live.ui.views

import io.github.psd2live.document.*



import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.*
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.*
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.*
import io.github.psd2live.ui.components.*
import io.github.psd2live.ui.state.Keymap
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.frostedGlass
import io.github.psd2live.ui.tutorial.TutorialTargetId
import io.github.psd2live.ui.tutorial.tutorialTarget
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.roundToInt
import io.github.psd2live.ui.theme.handCursor

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun PlacementSettingsPanel(
    editor: CanvasEditor,
    place: CreatePlacement,
    isClosing: Boolean,
    keymap: Keymap,
    focus: () -> Unit,
    titleModifier: Modifier = Modifier,
    windowActions: @Composable () -> Unit = {},
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current

    Column(
        modifier = Modifier
            .width(240.dp)
            .tutorialTarget(TutorialTargetId.PLACEMENT_PANEL)
            .frostedGlass(shape = RoundedCornerShape(6.dp), isHovered = true, elevation = 6.dp, alpha = 0.94f)
            .border(BorderStroke(1.dp, colors.border.copy(alpha = 0.85f)), RoundedCornerShape(6.dp))
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // 1. Header: Icon Badge + Title + Close Button
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .background(colors.accent.copy(alpha = 0.16f), RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center,
            ) {
                when (place.kind) {
                    CreatePlacementKind.WARP -> IconWarpDeformer(tint = colors.accent, modifier = Modifier.size(13.dp))
                    CreatePlacementKind.ROTATION -> IconRotationDeformer(tint = colors.accent, modifier = Modifier.size(13.dp))
                    CreatePlacementKind.PATH -> IconDeformPath(tint = colors.accent, modifier = Modifier.size(13.dp))
                }
            }
            Text(
                text = when (place.kind) {
                    CreatePlacementKind.WARP -> tr("editor.tool.create_warp")
                    CreatePlacementKind.ROTATION -> tr("editor.tool.create_rotation")
                    CreatePlacementKind.PATH -> tr("editor.pathDeform")
                },
                color = colors.textPrimary,
                style = typography.body.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                modifier = Modifier.weight(1f).then(titleModifier),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            windowActions()
            CompactIconButton(
                onClick = { if (!isClosing) { editor.cancelPlacement(); focus() } },
                size = 18.dp,
                tooltip = keymap.labelFor(ShortcutAction.CANCEL)?.let { "${tr("editor.placementCancel")} ($it)" } ?: tr("editor.placementCancel"),
            ) {
                IconClose(tint = colors.textMuted, modifier = Modifier.size(10.dp))
            }
        }

        // 2. Target relation info (single-line muted context)
        val relationText = buildString {
            val isParent = place.relation == CreateRelation.AS_PARENT
            append(tr(if (isParent) "editor.placementAsParentOf" else "editor.placementAsChildOf", place.anchorLabel))
            if (place.meshIds.isNotEmpty()) {
                append(" · ")
                append(tr("editor.placementMeshCount", place.meshIds.size))
            }
        }
        Text(
            text = relationText,
            color = colors.textMuted,
            fontSize = 9.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        // 3. Name and Part Fields
        if (place.kind != CreatePlacementKind.PATH) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("inspector.name"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(28.dp),
                )
                CompactTextField(
                    value = place.name,
                    onValueChange = { if (!isClosing) editor.updatePlacementName(it) },
                    modifier = Modifier.weight(1f),
                    height = 22.dp,
                )
            }

            run {
                val partOptions = listOf("" to tr("editor.warpPart.inherit")) +
                    editor.model.parts.map { it.id.raw to it.name }
                val partSelected = partOptions.firstOrNull { it.first == (place.partId ?: "") } ?: partOptions.first()
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = tr("inspector.part"),
                        color = colors.textMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.width(28.dp),
                    )
                    CompactDropdown(
                        items = partOptions,
                        selectedItem = partSelected,
                        onItemSelected = { if (!isClosing) editor.updatePlacementPart(it.first.takeIf { id -> id.isNotEmpty() }) },
                        itemLabel = { it.second },
                        modifier = Modifier.weight(1f),
                        height = 22.dp,
                    )
                }
            }
        }

        // 4. Grid Divisions (for WARP)
        if (place.kind == CreatePlacementKind.WARP) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("inspector.conversionDivision"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(48.dp),
                )
                MiniStepper(
                    value = place.cols,
                    onValueChange = { if (!isClosing) editor.updatePlacementGrid(place.rows, it) },
                    min = 1,
                    max = 32,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "×",
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 1.dp),
                )
                MiniStepper(
                    value = place.rows,
                    onValueChange = { if (!isClosing) editor.updatePlacementGrid(it, place.cols) },
                    min = 1,
                    max = 32,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("inspector.bezierDivision"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(48.dp),
                )
                MiniStepper(
                    value = place.bezierCols,
                    onValueChange = { if (!isClosing) editor.updatePlacementBezier(place.bezierRows, it) },
                    min = 1,
                    max = 16,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "×",
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 1.dp),
                )
                MiniStepper(
                    value = place.bezierRows,
                    onValueChange = { if (!isClosing) editor.updatePlacementBezier(it, place.bezierCols) },
                    min = 1,
                    max = 16,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 5. Rotation Angle (for ROTATION)
        if (place.kind == CreatePlacementKind.ROTATION) {
            val dx = place.tipX - place.originX
            val dy = place.tipY - place.originY
            val currentDeg = (atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI).let { if (it < 0) it + 360.0 else it }.roundToInt() % 360
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("editor.direction"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(28.dp),
                )
                MiniStepper(
                    value = currentDeg,
                    onValueChange = { if (!isClosing) editor.updatePlacementRotationDirection(it.toFloat()) },
                    min = 0,
                    max = 359,
                    step = 15,
                    unit = "°",
                    modifier = Modifier.width(82.dp),
                )
            }
        }

        // 6. Path parameters + point status (for PATH)
        if (place.kind == CreatePlacementKind.PATH) {
            val pointCount = editor.draft.size
            val isReady = pointCount >= 2
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().height(22.dp),
            ) {
                Text(
                    text = if (isReady) tr("editor.placementPathReady", pointCount) else tr("editor.placementPathNeedMore", pointCount),
                    color = if (isReady) colors.accent else colors.warning,
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (pointCount > 0) {
                    CompactButton(
                        text = tr("editor.undoPoint"),
                        onClick = { if (!isClosing) editor.undoDraftPoint() },
                        height = 20.dp,
                    )
                }
            }

            Text(
                text = tr("editor.pathEditLevel"),
                color = colors.textMuted,
                fontSize = 10.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(2, 3).forEach { level ->
                    CompactToggleChip(
                        text = "L$level",
                        selected = editor.pathLevel == level,
                        onToggle = { if (!isClosing) editor.pathLevel = level },
                        height = 22.dp,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("editor.width"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(36.dp),
                )
                io.github.psd2live.ui.components.CompactNumberSpinner(
                    value = editor.pathWidth.toDouble(),
                    onValueChange = { if (!isClosing) editor.pathWidth = it.coerceIn(0.0, 100000.0).toFloat() },
                    min = 0.0,
                    max = 100000.0,
                    decimals = 2,
                    step = 1.0,
                    height = 23.dp,
                    unit = "px",
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = tr("editor.hardness"),
                    color = colors.textMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.width(36.dp),
                )
                io.github.psd2live.ui.components.CompactNumberSpinner(
                    value = editor.pathHardness.toDouble(),
                    onValueChange = { if (!isClosing) editor.pathHardness = it.coerceIn(0.0, 100.0).toFloat() },
                    min = 0.0,
                    max = 100.0,
                    decimals = 2,
                    step = 1.0,
                    height = 23.dp,
                    unit = "%",
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                CompactToggleChip(
                    text = tr("editor.closePath"),
                    selected = editor.pathClosed,
                    onToggle = { if (!isClosing) editor.pathClosed = !editor.pathClosed },
                    height = 22.dp,
                )
            }

            Text(
                text = tr("editor.placementPathPreviewHint"),
                color = colors.textMuted,
                fontSize = 9.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )

            val finishKey = keymap.labelFor(ShortcutAction.FINISH_PATH).orEmpty()
            val cancelKey = keymap.labelFor(ShortcutAction.CANCEL).orEmpty()
            val createKey = keymap.labelFor(ShortcutAction.TOOL_CREATE_DEFORM_PATH).orEmpty()
            val deleteKey = keymap.labelFor(ShortcutAction.DELETE_SELECTION).orEmpty()
            Text(
                text = buildString {
                    if (createKey.isNotEmpty()) append(tr("editor.placementPathShortcutCreate", createKey))
                    if (finishKey.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append(tr("editor.placementPathShortcutFinish", finishKey))
                    }
                    if (deleteKey.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append(tr("editor.placementPathShortcutUndo", deleteKey))
                    }
                    if (cancelKey.isNotEmpty()) {
                        if (isNotEmpty()) append("  ·  ")
                        append(tr("editor.placementPathShortcutCancel", cancelKey))
                    }
                },
                color = colors.textMuted,
                fontSize = 9.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // 7. Action Buttons
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        ) {
            CompactButton(
                text = keymap.labelFor(ShortcutAction.CANCEL)?.let { "${tr("editor.placementCancel")} ($it)" } ?: tr("editor.placementCancel"),
                onClick = { if (!isClosing) { editor.cancelPlacement(); focus() } },
                modifier = Modifier.weight(1f),
                height = 24.dp,
                leadingIcon = { IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted) },
            )
            CompactButton(
                text = "${tr("editor.placementConfirm")} (Enter)",
                onClick = { if (!isClosing) { editor.confirmPlacement(); focus() } },
                isPrimary = true,
                enabled = !isClosing && editor.editable && !editor.busy &&
                    (place.kind != CreatePlacementKind.PATH || editor.draft.size >= 2),
                modifier = Modifier.weight(1f),
                height = 24.dp,
                leadingIcon = { IconCheck(modifier = Modifier.size(9.dp), tint = colors.accentText) },
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun MiniStepper(
    value: Int,
    onValueChange: (Int) -> Unit,
    min: Int = 1,
    max: Int = 32,
    step: Int = 1,
    unit: String = "",
    modifier: Modifier = Modifier,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val textFieldState = remember { TextFieldState(initialText = value.toString()) }
    var syncedText by remember { mutableStateOf(value.toString()) }
    var isFocused by remember { mutableStateOf(false) }
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentMin by rememberUpdatedState(min)
    val currentMax by rememberUpdatedState(max)

    LaunchedEffect(value, isFocused) {
        val target = value.toString()
        val currentText = textFieldState.text.toString()
        val matchesValue = isFocused && currentText.toIntOrNull()?.coerceIn(currentMin, currentMax) == value
        if (!matchesValue && currentText != target) {
            syncedText = target
            textFieldState.setTextAndPlaceCursorAtEnd(target)
        }
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }.collect { input ->
            if (input == syncedText) return@collect
            syncedText = input
            input.toIntOrNull()?.let { num ->
                currentOnValueChange(num.coerceIn(currentMin, currentMax))
            }
        }
    }

    Row(
        modifier = modifier
            .height(22.dp)
            .background(colors.inputBackground, RoundedCornerShape(3.dp))
            .border(
                BorderStroke(1.dp, if (isFocused) colors.accent else colors.border),
                RoundedCornerShape(3.dp),
            )
            .onPointerEvent(PointerEventType.Scroll) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                val dy = change.scrollDelta.y
                if (dy < 0f) {
                    onValueChange((value + step).coerceAtMost(max))
                } else if (dy > 0f) {
                    onValueChange((value - step).coerceAtLeast(min))
                }
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Decrement button
        Box(
            modifier = Modifier
                .width(18.dp)
                .fillMaxHeight()
                .clickable(enabled = value > min) {
                    onValueChange((value - step).coerceAtLeast(min))
                }
                .handCursor(value > min),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "-",
                color = if (value > min) colors.textPrimary else colors.textDisabled,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        // Center text / input
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            BasicTextField(
                state = textFieldState,
                inputTransformation = InputTransformation {
                    val raw = asCharSequence().toString()
                    val filtered = raw.filter { it.isDigit() }.take(4)
                    if (filtered != raw) replace(0, length, filtered)
                },
                outputTransformation = if (!isFocused && unit.isNotEmpty()) OutputTransformation { append(unit) } else null,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focusState ->
                        isFocused = focusState.isFocused
                        if (!focusState.isFocused) {
                            val target = value.toString()
                            if (textFieldState.text.toString() != target) {
                                syncedText = target
                                textFieldState.setTextAndPlaceCursorAtEnd(target)
                            }
                        }
                    },
                textStyle = typography.mono.copy(
                    color = colors.textPrimary,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                ),
                cursorBrush = SolidColor(colors.accent),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        }

        // Increment button
        Box(
            modifier = Modifier
                .width(18.dp)
                .fillMaxHeight()
                .clickable(enabled = value < max) {
                    onValueChange((value + step).coerceAtMost(max))
                }
                .handCursor(value < max),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "+",
                color = if (value < max) colors.textPrimary else colors.textDisabled,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
