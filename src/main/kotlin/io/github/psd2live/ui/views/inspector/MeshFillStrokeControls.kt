/**
 * Reusable Compose controls for configuring solid mesh fill color/opacity and boundary edge strokes.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import io.github.psd2live.ui.components.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.core.MeshFillStrokeOptions
import io.github.psd2live.core.MeshSolidFillStroke
import io.github.psd2live.core.MeshStrokePlacement
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.ColorPickerSwatch
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.CompactNumberSpinner
import io.github.psd2live.ui.components.CompactSlider
import io.github.psd2live.ui.components.CompactToggleChip
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.physics.FieldLabel
import kotlin.math.roundToInt

/**
 * Reusable controls for filling a mesh with a solid color and/or stroking its boundary edges.
 * Used both inline in [MeshPanelView] and inside [io.github.psd2live.ui.components.MeshFillStrokeDialog].
 */
@Composable
internal fun MeshFillStrokeControls(
    sampledColor: Int?,
    options: MeshFillStrokeOptions,
    onOptionsChange: (MeshFillStrokeOptions) -> Unit,
    onSampleFillColor: () -> Unit,
    enabled: Boolean,
    showApplyButton: Boolean = true,
    onApply: () -> Unit = {},
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current

    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        CompactCheckbox(
            checked = options.fillEnabled,
            onCheckedChange = { onOptionsChange(options.copy(fillEnabled = it)) },
            label = tr("mesh.fillStroke.fillEnabled"),
            enabled = enabled,
        )

        if (options.fillEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.fillColor"))
                ColorPickerSwatch(
                    color = options.fillColor and 0xFFFFFF,
                    enabled = enabled,
                    onColorChanged = { rgb ->
                        onOptionsChange(options.copy(fillColor = (0xFF shl 24) or (rgb and 0xFFFFFF)))
                    },
                    sampledColor = sampledColor?.and(0xFFFFFF),
                )
                Text(
                    text = String.format("#%06X", options.fillColor and 0xFFFFFF),
                    style = typography.caption.copy(fontSize = 10.sp, fontFamily = FontFamily.Monospace),
                    color = colors.textMuted,
                )
                Spacer(Modifier.weight(1f))
                CompactButton(
                    text = tr("mesh.fillStroke.sample"),
                    onClick = onSampleFillColor,
                    enabled = enabled,
                    height = 20.dp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.opacity"))
                CompactSlider(
                    value = options.fillOpacity,
                    onValueChange = { onOptionsChange(options.copy(fillOpacity = it)) },
                    valueRange = 0f..1f,
                    enabled = enabled,
                    height = 14.dp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(options.fillOpacity * 100f).roundToInt()}%",
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textMuted,
                    modifier = Modifier.width(34.dp),
                )
            }
        }

        CompactCheckbox(
            checked = options.strokeEnabled,
            onCheckedChange = { onOptionsChange(options.copy(strokeEnabled = it)) },
            label = tr("mesh.fillStroke.strokeEnabled"),
            enabled = enabled,
        )

        if (options.strokeEnabled) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.strokeColor"))
                ColorPickerSwatch(
                    color = options.strokeColor and 0xFFFFFF,
                    enabled = enabled,
                    onColorChanged = { rgb ->
                        onOptionsChange(options.copy(strokeColor = (0xFF shl 24) or (rgb and 0xFFFFFF)))
                    },
                    sampledColor = sampledColor?.let { MeshSolidFillStroke.suggestedStrokeColor(it) and 0xFFFFFF },
                )
                Text(
                    text = String.format("#%06X", options.strokeColor and 0xFFFFFF),
                    style = typography.caption.copy(fontSize = 10.sp, fontFamily = FontFamily.Monospace),
                    color = colors.textMuted,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.strokeWidth"))
                CompactSlider(
                    value = options.strokeWidth.coerceIn(0.5f, 32f),
                    onValueChange = { onOptionsChange(options.copy(strokeWidth = it)) },
                    valueRange = 0.5f..32f,
                    enabled = enabled,
                    height = 14.dp,
                    modifier = Modifier.weight(1f),
                )
                CompactNumberSpinner(
                    value = options.strokeWidth.toDouble(),
                    onValueChange = {
                        onOptionsChange(options.copy(strokeWidth = it.toFloat().coerceIn(
                            MeshSolidFillStroke.MIN_STROKE_WIDTH,
                            MeshSolidFillStroke.MAX_STROKE_WIDTH,
                        )))
                    },
                    min = MeshSolidFillStroke.MIN_STROKE_WIDTH.toDouble(),
                    max = MeshSolidFillStroke.MAX_STROKE_WIDTH.toDouble(),
                    step = 0.5,
                    decimals = 1,
                    unit = tr("settings.unit.px"),
                    enabled = enabled,
                    modifier = Modifier.width(62.dp),
                    height = 20.dp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.placement"))
                MeshStrokePlacement.entries.forEach { placement ->
                    CompactToggleChip(
                        text = tr("mesh.fillStroke.placement.${placement.name.lowercase()}"),
                        selected = options.strokePlacement == placement,
                        onToggle = { onOptionsChange(options.copy(strokePlacement = placement)) },
                        height = 22.dp,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FieldLabel(tr("mesh.fillStroke.opacity"))
                CompactSlider(
                    value = options.strokeOpacity,
                    onValueChange = { onOptionsChange(options.copy(strokeOpacity = it)) },
                    valueRange = 0f..1f,
                    enabled = enabled,
                    height = 14.dp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(options.strokeOpacity * 100f).roundToInt()}%",
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textMuted,
                    modifier = Modifier.width(34.dp),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FieldLabel(tr("mesh.fillStroke.smoothness"))
            CompactSlider(
                value = options.smoothness,
                onValueChange = { onOptionsChange(options.copy(smoothness = it)) },
                valueRange = 0f..1f,
                enabled = enabled,
                height = 14.dp,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${(options.smoothness * 100f).roundToInt()}%",
                style = typography.caption.copy(fontSize = 10.sp),
                color = colors.textMuted,
                modifier = Modifier.width(34.dp),
            )
        }

        if (showApplyButton) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                CompactButton(
                    text = tr("paint.fillStroke.apply"),
                    onClick = onApply,
                    enabled = enabled && (options.fillEnabled || options.strokeEnabled),
                    isPrimary = true,
                    height = 22.dp,
                )
            }
        }
    }
}
