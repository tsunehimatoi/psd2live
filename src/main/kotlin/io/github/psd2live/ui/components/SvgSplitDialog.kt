package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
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
import io.github.psd2live.application.WorkspaceDrawingEdits
import io.github.psd2live.application.WorkspaceVectorSplit
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlin.math.abs

private val DENSITY_PRESETS = listOf(1f, 2f, 4f)

private fun formatDensityLabel(density: Float): String {
	val rounded = density.toInt()
	return if (abs(density - rounded) < 0.001f) "${rounded}×" else "${"%.2f".format(density).trimEnd('0').trimEnd('.')}×"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SvgResolutionDialog(
	itemName: String,
	currentWidth: Int,
	currentHeight: Int,
	currentDensity: Float?,
	onDismiss: () -> Unit,
	onApplyDensity: (Float) -> Unit,
	onApplySize: (Int, Int) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	var selectedDensity by remember(currentDensity) {
		mutableStateOf(DENSITY_PRESETS.firstOrNull { currentDensity != null && abs(it - currentDensity) < 0.01f })
	}
	var sizeText by remember(currentWidth, currentHeight) { mutableStateOf("${currentWidth}x${currentHeight}") }
	var validationError by remember { mutableStateOf<String?>(null) }

	fun submit() {
		val density = selectedDensity
		if (density != null) {
			onApplyDensity(density)
			return
		}
		val parts = sizeText.lowercase().split('x', '×', ' ', ',').mapNotNull { it.trim().toIntOrNull() }
		if (parts.size == 2 && parts[0] > 0 && parts[1] > 0) {
			onApplySize(parts[0], parts[1])
		} else {
			validationError = tr("materials.resolution.invalid")
		}
	}

	ModalDialogFrame(
		width = 400.dp,
		title = tr("svg.resolution.title"),
		subtitle = itemName,
		onDismiss = onDismiss,
		onConfirm = ::submit,
		bodySpacing = 10.dp,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss)
			CompactButton(tr("dialog.ok"), onClick = ::submit, isPrimary = true)
		},
	) {
		Text(
			text = tr("svg.resolution.current", currentWidth, currentHeight),
			style = typography.caption,
			color = colors.textMuted,
		)

		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				text = tr("svg.resolution.densityPresets"),
				style = typography.body.copy(fontWeight = FontWeight.Medium),
				color = colors.textPrimary,
			)
			FlowRow(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				DENSITY_PRESETS.forEach { preset ->
					CompactToggleChip(
						text = formatDensityLabel(preset),
						selected = selectedDensity != null && abs(selectedDensity!! - preset) < 0.01f,
						onToggle = {
							selectedDensity = preset
							validationError = null
						},
					)
				}
			}
		}

		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				text = tr("svg.resolution.customSize"),
				style = typography.body.copy(fontWeight = FontWeight.Medium),
				color = colors.textPrimary,
			)
			CompactTextField(
				value = sizeText,
				onValueChange = {
					sizeText = it
					selectedDensity = null
					validationError = null
				},
				placeholder = "${currentWidth}x${currentHeight}",
				isMono = true,
				selectAllOnFocus = true,
				onCommit = ::submit,
				modifier = Modifier.fillMaxWidth(),
			)
		}

		validationError?.let { err ->
			Text(text = err, style = typography.caption, color = colors.error)
		}
	}
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SvgSplitDialog(
	materialName: String,
	svgContent: String,
	defaultDensity: Float,
	hasLinkedLayer: Boolean,
	onDismiss: () -> Unit,
	onConfirm: (mode: String, density: Float, placeLayers: Boolean, replaceSourceLayer: Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current

	val inspectedParts = remember(svgContent) {
		runCatching { WorkspaceVectorSplit.inspectParts(svgContent) }.getOrDefault(emptyList())
	}
	var mode by remember { mutableStateOf("groups") }
	var densityText by remember(defaultDensity) {
		val clamped = defaultDensity.coerceIn(WorkspaceDrawingEdits.MIN_DENSITY, WorkspaceDrawingEdits.MAX_DENSITY)
		mutableStateOf(
			if (abs(clamped - clamped.toInt()) < 0.001f) clamped.toInt().toString()
			else "%.2f".format(clamped).trimEnd('0').trimEnd('.'),
		)
	}
	var placeLayers by remember(hasLinkedLayer) { mutableStateOf(true) }
	var replaceSourceLayer by remember(hasLinkedLayer) { mutableStateOf(hasLinkedLayer) }
	var validationError by remember { mutableStateOf<String?>(null) }

	val parsedDensity = densityText.trim().toFloatOrNull()
		?.takeIf { it.isFinite() && it >= WorkspaceDrawingEdits.MIN_DENSITY && it <= WorkspaceDrawingEdits.MAX_DENSITY }

	fun submit() {
		val d = parsedDensity
		if (d == null) {
			validationError = tr(
				"svg.split.invalidDensity",
				WorkspaceDrawingEdits.MIN_DENSITY.toString(),
				WorkspaceDrawingEdits.MAX_DENSITY.toString(),
			)
			return
		}
		onConfirm(mode, d, placeLayers, placeLayers && hasLinkedLayer && replaceSourceLayer)
	}

	ModalDialogFrame(
		width = 430.dp,
		title = tr("svg.split.title"),
		subtitle = materialName,
		onDismiss = onDismiss,
		onConfirm = ::submit,
		bodySpacing = 10.dp,
		footer = {
			CompactButton(tr("action.cancel"), onClick = onDismiss)
			CompactButton(
				tr("svg.split.confirm"),
				onClick = ::submit,
				enabled = parsedDensity != null,
				isPrimary = true,
			)
		},
	) {
		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				text = tr("svg.split.mode"),
				style = typography.body.copy(fontWeight = FontWeight.Medium),
				color = colors.textPrimary,
			)
			FlowRow(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactToggleChip(
					text = tr("svg.split.mode.groups"),
					selected = mode == "groups",
					onToggle = { mode = "groups" },
				)
				CompactToggleChip(
					text = tr("svg.split.mode.elements"),
					selected = mode == "elements",
					onToggle = { mode = "elements" },
				)
			}
		}

		Column(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Control))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Control))
				.padding(8.dp),
			verticalArrangement = Arrangement.spacedBy(4.dp),
		) {
			Text(
				text = tr("svg.split.detectedGroups", inspectedParts.size),
				style = typography.caption.copy(fontWeight = FontWeight.Medium),
				color = colors.textPrimary,
			)
			if (inspectedParts.isNotEmpty()) {
				val previewNames = inspectedParts.take(6).joinToString(", ") { it.name }
				val suffix = if (inspectedParts.size > 6) " …" else ""
				Text(
					text = previewNames + suffix,
					style = typography.caption,
					color = colors.textMuted,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
				)
			}
		}

		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			Text(
				text = tr("svg.split.density"),
				style = typography.body.copy(fontWeight = FontWeight.Medium),
				color = colors.textPrimary,
			)
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalAlignment = Alignment.CenterVertically,
			) {
				DENSITY_PRESETS.forEach { preset ->
					CompactToggleChip(
						text = formatDensityLabel(preset),
						selected = parsedDensity != null && abs(parsedDensity - preset) < 0.01f,
						onToggle = {
							densityText = preset.toInt().toString()
							validationError = null
						},
					)
				}
				CompactTextField(
					value = densityText,
					onValueChange = {
						densityText = it
						validationError = null
					},
					placeholder = "2",
					isMono = true,
					onCommit = ::submit,
					modifier = Modifier.weight(1f),
				)
			}
		}

		Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
			CompactCheckbox(
				checked = placeLayers,
				onCheckedChange = { placeLayers = it },
				label = tr("svg.split.placeLayers"),
			)
			if (hasLinkedLayer && placeLayers) {
				CompactCheckbox(
					checked = replaceSourceLayer,
					onCheckedChange = { replaceSourceLayer = it },
					label = tr("svg.split.replaceSourceLayer"),
				)
			}
		}

		validationError?.let { err ->
			Text(text = err, style = typography.caption, color = colors.error)
		}
	}
}
