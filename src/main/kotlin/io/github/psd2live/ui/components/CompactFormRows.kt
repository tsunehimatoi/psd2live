/** Shared compact labeled form rows, draft sliders, toggles, dropdowns, and field hints. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import java.util.Locale

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FormLabel(
    text: String,
    width: Dp,
    align: TextAlign,
    tooltip: String?,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val label: @Composable () -> Unit = {
        Text(
            text = text,
            style = typography.caption.copy(fontSize = 11.sp),
            color = colors.textPrimary,
            textAlign = align,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(width),
        )
    }
    if (tooltip.isNullOrBlank()) {
        label()
        return
    }
    TooltipArea(
        tooltip = {
            Surface(
                color = colors.panelElevated,
                shape = RoundedCornerShape(Corners.Control),
                border = BorderStroke(1.dp, colors.border),
                elevation = 4.dp,
            ) {
                Text(
                    text = tooltip,
                    style = typography.caption.copy(fontSize = 10.sp),
                    color = colors.textPrimary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        },
        delayMillis = Motion.TooltipDelay,
    ) {
        label()
    }
}

/** Standard compact DCC form row with a fixed-width label and trailing row-scoped controls. */
@Composable
fun CompactFormRow(
    label: String,
    modifier: Modifier = Modifier,
    labelWidth: Dp = 88.dp,
    tooltip: String? = null,
    labelAlign: TextAlign = TextAlign.End,
    spacing: Dp = 6.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        FormLabel(text = label, width = labelWidth, align = labelAlign, tooltip = tooltip)
        content()
    }
}

/** Compact slider row that emits draft samples during drag and commits once on release. */
@Composable
fun CompactDraftSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onDraftChange: (Float) -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier = Modifier,
    tooltip: String? = null,
    labelWidth: Dp = 88.dp,
    labelAlign: TextAlign = TextAlign.End,
    valueWidth: Dp = 36.dp,
    quantize: ((Float) -> Float)? = null,
    valueFormat: (Float) -> String = { String.format(Locale.US, "%.2f", it) },
    enabled: Boolean = true,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    CompactFormRow(
        label = label,
        modifier = modifier,
        labelWidth = labelWidth,
        tooltip = tooltip,
        labelAlign = labelAlign,
    ) {
        CompactSlider(
            value = value,
            onValueChange = { raw -> onDraftChange(quantize?.invoke(raw) ?: raw) },
            onValueChangeFinished = onCommit,
            modifier = Modifier.weight(1f),
            valueRange = range,
            enabled = enabled,
        )
        Text(
            text = valueFormat(value),
            style = typography.monoSmall,
            color = if (enabled) colors.textPrimary else colors.textDisabled,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(valueWidth),
        )
    }
}

/** Compact labeled boolean toggle row backed by [CompactCheckbox]. */
@Composable
fun CompactToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tooltip: String? = null,
    labelWidth: Dp = 88.dp,
    labelAlign: TextAlign = TextAlign.End,
    enabled: Boolean = true,
) {
    CompactFormRow(
        label = label,
        modifier = modifier,
        labelWidth = labelWidth,
        tooltip = tooltip,
        labelAlign = labelAlign,
    ) {
        CompactCheckbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

/** Compact labeled dropdown row backed by [CompactDropdown]. */
@Composable
fun <T> CompactDropdownRow(
    label: String,
    options: List<T>,
    selected: T,
    onSelected: (T) -> Unit,
    itemLabel: (T) -> String,
    modifier: Modifier = Modifier,
    tooltip: String? = null,
    labelWidth: Dp = 88.dp,
    labelAlign: TextAlign = TextAlign.End,
    enabled: Boolean = true,
    itemEnabled: (T) -> Boolean = { true },
    height: Dp = 22.dp,
) {
    CompactFormRow(
        label = label,
        modifier = modifier,
        labelWidth = labelWidth,
        tooltip = tooltip,
        labelAlign = labelAlign,
    ) {
        CompactDropdown(
            items = options,
            selectedItem = selected,
            onItemSelected = onSelected,
            modifier = Modifier.weight(1f),
            itemLabel = itemLabel,
            itemEnabled = itemEnabled,
            enabled = enabled,
            height = height,
        )
    }
}

/** Caption helper line beneath form rows; [warning] switches to the theme warning color. */
@Composable
fun CompactFieldHint(
    text: String,
    modifier: Modifier = Modifier,
    warning: Boolean = false,
) {
    val colors = LocalToolColors.current
    Text(
        text = text,
        style = LocalToolTypography.current.caption,
        color = if (warning) colors.warning else colors.textMuted,
        modifier = modifier.padding(start = 4.dp),
    )
}
