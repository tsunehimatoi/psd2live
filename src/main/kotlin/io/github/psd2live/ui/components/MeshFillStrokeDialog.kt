/** Modal dialog for configuring solid fill and stroke options on an active paint mesh session. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.MeshFillStrokeOptions
import io.github.psd2live.core.MeshSolidFillStroke
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.views.MeshFillStrokeControls

@Composable
internal fun MeshFillStrokeDialog(
    offer: PSD2LiveViewModel.MeshFillStrokeOffer,
    onSample: () -> Int?,
    onConfirm: (MeshFillStrokeOptions) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current
    val editor = offer.editor
    val canApply = editor.paintSession === offer.session && editor.editable && !editor.isPainting &&
        !editor.paintTransformInFlight && !editor.paintWorking
    var sampled by remember(offer) { mutableStateOf(offer.sampledColor) }
    var options by remember(offer) {
        val fill = offer.sampledColor ?: MeshFillStrokeOptions().fillColor
        val stroke = offer.sampledColor?.let { MeshSolidFillStroke.suggestedStrokeColor(it) }
            ?: MeshFillStrokeOptions().strokeColor
        mutableStateOf(MeshFillStrokeOptions(fillColor = fill, strokeColor = stroke))
    }

    ModalDialogFrame(
        title = tr("paint.fillStroke.dialogTitle", offer.layerName),
        onDismiss = onDismiss,
        width = 380.dp,
        footer = {
            CompactButton(tr("action.cancel"), onDismiss)
            CompactButton(
                text = tr("paint.fillStroke.apply"),
                onClick = { if (editor.paintSession === offer.session) onConfirm(options) },
                enabled = canApply && (options.fillEnabled || options.strokeEnabled),
                isPrimary = true,
            )
        },
    ) {
        Text(
            text = tr("paint.fillStroke.dialogHint"),
            style = typography.caption,
            color = colors.textMuted,
            modifier = Modifier.fillMaxWidth(),
        )
        MeshFillStrokeControls(
            sampledColor = sampled,
            options = options,
            onOptionsChange = { options = it },
            onSampleFillColor = {
                val color = if (editor.paintSession === offer.session) onSample() else null
                color?.let { c ->
                    sampled = c
                    options = options.copy(fillColor = c)
                }
            },
            enabled = canApply,
            showApplyButton = false,
        )
    }
}
