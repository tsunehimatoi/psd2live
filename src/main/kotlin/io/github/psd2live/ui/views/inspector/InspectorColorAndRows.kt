/** Shared inspector form chrome, color picker row, action buttons, and RGB/hex conversion helpers. */
package io.github.psd2live.ui.views

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.github.psd2live.i18n.tr
import io.github.psd2live.rig.model.ColorRgb
import io.github.psd2live.ui.components.ColorPickerPopupContent
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.CompactTextField
import io.github.psd2live.ui.components.GridIcon
import io.github.psd2live.ui.components.IconReset
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ReferenceTarget
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** Elevated bordered section container with a title label used across inspector panels. */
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

/** Standard form row layout: right-aligned label on the left, input controls on the right. */
@Composable
internal fun InspectorFormRow(
    label: String,
    modifier: Modifier = Modifier,
    /** Sections of longer labels widen the column; inspectors keep the default. */
    labelWidth: Dp = 88.dp,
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
    Text(
        text = text,
        style = LocalToolTypography.current.caption,
        color = if (warning) colors.warning else colors.textMuted,
        modifier = modifier.padding(start = 4.dp),
    )
}

/** Color row with rectangular swatch popup picker, hex text field, and reset button. */
@Composable
internal fun InspectorColorRow(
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
                        .handCursor(),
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

/** Compact square icon action button for inspector rows. */
@Composable
internal fun ActionButton(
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

/** A list icon: pick the clip ID from known drawables. */
@Composable
internal fun ListIcon(color: Color, modifier: Modifier = Modifier.size(13.dp)) = GridIcon(modifier, color) {
    for (y in floatArrayOf(4.6f, 9f, 13.4f)) {
        dot(3.4f, y, 1.3f)
        line(6.6f, y, 15.2f, y)
    }
}

/** A crosshair icon: pick the clip ID on the canvas. */
@Composable
internal fun TargetIcon(color: Color, modifier: Modifier = Modifier.size(13.dp)) = GridIcon(modifier, color) {
    ring(9f, 9f, 5.6f)
    line(9f, 1.6f, 9f, 5.4f)
    line(9f, 12.6f, 9f, 16.4f)
    line(1.6f, 9f, 5.4f, 9f)
    line(12.6f, 9f, 16.4f, 9f)
    dot(9f, 9f, 1.2f)
}

internal fun colorRgbToInt(rgb: ColorRgb): Int {
    val (r, g, b) = rgb.toBytes()
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}

internal fun colorRgbToHex(rgb: ColorRgb): String {
    val (r, g, b) = rgb.toBytes()
    return String.format("#%02X%02X%02X", r, g, b)
}

internal fun intToColorRgb(intColor: Int): ColorRgb {
    val r = ((intColor shr 16) and 0xFF) / 255f
    val g = ((intColor shr 8) and 0xFF) / 255f
    val b = (intColor and 0xFF) / 255f
    return ColorRgb(r, g, b)
}

internal fun parseHexToColorRgb(hex: String): ColorRgb? {
    val clean = hex.trim().removePrefix("#")
    if (clean.length != 6) return null
    val rgb = clean.toIntOrNull(16) ?: return null
    return intToColorRgb(rgb)
}

private fun ColorRgb.toBytes(): Triple<Int, Int, Int> = Triple(
    (red.coerceIn(0f, 1f) * 255f).roundToInt(),
    (green.coerceIn(0f, 1f) * 255f).roundToInt(),
    (blue.coerceIn(0f, 1f) * 255f).roundToInt(),
)

/** A colour as the `static` action takes it: three 0..1 channels. */
internal fun ColorRgb.toJsonArray(): JsonArray =
    JsonArray(listOf(JsonPrimitive(red), JsonPrimitive(green), JsonPrimitive(blue)))

/** Shared continuous opacity control for meshes, deformers, and reference layers. */
@Composable
internal fun InspectorOpacityRow(
    value: Float,
    kind: String,
    id: String,
    viewModel: PSD2LiveViewModel,
    reference: ReferenceTarget.Layer? = null,
) {
    val draft by viewModel.referenceOpacityDraft.collectAsState()
    val opacity = draft?.takeIf { it.target == reference }?.opacity ?: value
    val token = "$kind.opacity.$id"
    InspectorFormRow(label = tr("inspector.opacity")) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CompactSlider(
                value = opacity,
                onValueChange = { next ->
                    if (reference != null) viewModel.previewReferenceOpacity(reference, next)
                    else viewModel.applyRigStaticLive(token, kind, id, "opacity" to JsonPrimitive(next))
                },
                onValueChangeFinished = {
                    if (reference != null) {
                        viewModel.commitReferenceOpacity(
                            reference,
                            viewModel.referenceOpacityDraft.value?.takeIf { it.target == reference }?.opacity ?: opacity,
                        )
                    } else {
                        viewModel.endEditorField(token)
                    }
                },
                modifier = Modifier.weight(1f),
                height = 23.dp,
            )
            Text(
                text = "${(opacity * 100f).roundToInt()}%",
                color = LocalToolColors.current.textPrimary,
                style = LocalToolTypography.current.monoSmall,
                textAlign = TextAlign.End,
                modifier = Modifier.width(36.dp),
            )
        }
    }
}
