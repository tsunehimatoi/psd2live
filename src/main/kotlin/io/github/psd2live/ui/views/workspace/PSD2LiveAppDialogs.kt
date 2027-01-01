/**
 * Application-level modal dialog host for errors, exports, project prompts, and vector/HD dialogs.
 */
package io.github.psd2live.ui.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.unit.dp
import io.github.psd2live.application.WorkspaceDrawingEdits
import io.github.psd2live.document.art.LayerRaster
import io.github.psd2live.document.asset.AssetKind
import io.github.psd2live.document.canvasRect
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.ExportDialog
import io.github.psd2live.ui.components.ExportPsdDialog
import io.github.psd2live.ui.components.ExportSuccessDialog
import io.github.psd2live.ui.components.HdComparisonDialog
import io.github.psd2live.ui.components.ImageLightboxDialog
import io.github.psd2live.ui.components.LegacyProjectMigrationDialog
import io.github.psd2live.ui.components.ModalDialogFrame
import io.github.psd2live.ui.components.ModalMessage
import io.github.psd2live.ui.components.ModalTone
import io.github.psd2live.ui.components.OtherFormatExportDialog
import io.github.psd2live.ui.components.ProjectLocationDialog
import io.github.psd2live.ui.components.SvgPaintOrderDialog
import io.github.psd2live.ui.components.SvgResolutionDialog
import io.github.psd2live.ui.components.SvgSplitDialog
import io.github.psd2live.ui.components.UntrustedPluginDialog
import io.github.psd2live.ui.state.AppPrompt
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ProjectConflictPromptState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PSD2LiveAppDialogs(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	window: ComposeWindow?,
	onChooseOutput: () -> Unit,
) {
	// Error Message Modal
	state.errorMessage?.let { error ->
		ModalDialog(
			title = tr("dialog.failure.title"),
			message = error,
			onDismiss = { viewModel.clearErrorMessage() },
			isError = true,
		)
	}

	state.exportSuccess?.let { success ->
		ExportSuccessDialog(
			success = success,
			onOpenFolder = {
				openFolder(success.folder)
				viewModel.clearExportSuccess()
			},
			onDismiss = { viewModel.clearExportSuccess() },
			onDontShowAgain = {
				viewModel.setPromptEnabled(AppPrompt.EXPORT_SUCCESS, false)
				viewModel.clearExportSuccess()
			},
		)
	}

	state.lightboxImage?.let { imgBytes ->
		ImageLightboxDialog(
			imageBytes = imgBytes,
			title = state.lightboxTitle,
			onDismiss = { viewModel.closeLightbox() },
		)
	}

	ProjectLocationDialog(state, viewModel, window)
	state.legacyMigrationPrompt?.let { prompt ->
		LegacyProjectMigrationDialog(
			prompt = prompt,
			onCancel = viewModel::dismissLegacyMigrationPrompt,
			onExecuteMigration = viewModel::executeLegacyMigration,
		)
	}
	state.projectConflictPrompt?.let { prompt ->
		ProjectConflictDialog(
			prompt = prompt,
			onSwitchToWindow = viewModel::focusConflictingInstance,
			onOpenAsCopy = viewModel::openConflictingProjectAsCopy,
			onCancel = viewModel::dismissProjectConflict,
		)
	}
	state.untrustedPluginPrompt?.let { prompt ->
		UntrustedPluginDialog(
			prompt = prompt,
			onKeepMaterialized = viewModel::keepUntrustedPluginsMaterialized,
			onTrustAndEnable = viewModel::trustPendingEmbeddedPlugins,
		)
	}
	ExportDialog(
		state = state,
		viewModel = viewModel,
		onChooseOutput = onChooseOutput,
		onDismiss = { viewModel.closeExportDialog() },
	)
	ExportPsdDialog(state, viewModel, window)
	OtherFormatExportDialog(state, viewModel, onChooseOutput = onChooseOutput)
	AnimationAuthoringDialogHost(state, viewModel)

	state.svgOrderRequest?.let { request ->
		key(state.projectOpenGeneration, request) {
			val layer = state.previewModel?.analysis?.source?.layers?.firstOrNull { it.id.raw == request.layerId }
			val item = request.materialId?.let(state.assets::asset) ?: state.assetOfLayer(request.layerId)
			val original by produceState<LayerRaster?>(
				null, item?.id, item?.hdOriginal, layer,
			) {
				value = withContext(Dispatchers.Default) {
					item?.hdOriginal?.decodeRaster() ?: layer?.raster?.takeIf { item?.svg == null }
				}
			}
			SvgPaintOrderDialog(
				layer?.name ?: item?.name.orEmpty(),
				request.layerId?.let { state.layout.hdCandidates[it]?.svg } ?: item?.svg,
				original,
				layer?.canvasRect() ?: item?.defaultPlacement,
				state.layout.drawingKit,
			) { viewModel.showSvgOrder() }
		}
	}
	val resolutionMaterial = state.svgResolutionMaterialId?.let(state.assets::asset)
	state.hdComparisonLayerId?.takeIf { it in state.layout.hdCandidates }?.let { id ->
		val pose = if (state.activeCanvas.mode == CanvasMode.PREVIEW) {
			viewModel.livePose.value.ifEmpty { state.previewParameterValues }
		} else state.parameterValues
		HdComparisonDialog(id, pose, state.assetOfLayer(id)?.hdOriginal == null, viewModel)
	}
	if (resolutionMaterial != null && state.canSetResolution(resolutionMaterial)) {
		val approxDensity = resolutionMaterial.defaultPlacement?.takeIf { it.width > 0 }?.let {
			resolutionMaterial.width.toFloat() / it.width
		}
		SvgResolutionDialog(
			itemName = resolutionMaterial.name,
			currentWidth = resolutionMaterial.width,
			currentHeight = resolutionMaterial.height,
			currentDensity = approxDensity,
			onDismiss = { viewModel.dismissSvgResolution() },
			onApplyDensity = { density ->
				viewModel.dismissSvgResolution()
				viewModel.setMaterialDensity(resolutionMaterial.id.raw, density)
			},
			onApplySize = { width, height ->
				viewModel.dismissSvgResolution()
				viewModel.setMaterialResolution(resolutionMaterial.id.raw, width, height)
			},
		)
	}

	val splitRequest = state.svgSplitRequest
	val splitMaterial = splitRequest?.materialId?.let(state.assets::asset)
	val splitSvg = splitMaterial?.svg
	if (splitRequest != null && splitMaterial != null && splitMaterial.kind == AssetKind.VECTOR && splitSvg != null) {
		val defaultDensity = splitMaterial.defaultPlacement?.takeIf { it.width > 0 }?.let {
			(splitMaterial.width.toFloat() / it.width).coerceIn(
				WorkspaceDrawingEdits.MIN_DENSITY,
				WorkspaceDrawingEdits.MAX_DENSITY,
			)
		} ?: 2f
		SvgSplitDialog(
			materialName = splitMaterial.name,
			svgContent = splitSvg,
			defaultDensity = defaultDensity,
			onDismiss = { viewModel.dismissSvgSplit() },
			onConfirm = { groups, density, placeLayers ->
				viewModel.dismissSvgSplit()
				viewModel.splitSvgMaterial(
					id = if (splitRequest.layerId == null) splitMaterial.id.raw else null,
					layerId = splitRequest.layerId,
					groups = groups,
					density = density,
					placeLayers = placeLayers,
				)
			},
		)
	}

	val saveError = state.projectSaveError
	if (!state.showProjectLocationDialog && saveError != null) {
		ModalDialog(
			title = tr("project.saveFailed"),
			message = saveError,
			onDismiss = { viewModel.clearProjectSaveError() },
			isError = true,
			confirmText = tr("dialog.ok"),
		)
	}
}

@Composable
private fun ModalDialog(
	title: String,
	message: String,
	onDismiss: () -> Unit,
	isError: Boolean = false,
	confirmText: String = tr("dialog.ok"),
) {
	ModalDialogFrame(
		title = title,
		onDismiss = onDismiss,
		width = 440.dp,
		tone = if (isError) ModalTone.ERROR else ModalTone.NONE,
		onConfirm = onDismiss,
		footer = { CompactButton(text = confirmText, onClick = onDismiss, isPrimary = true) },
	) {
		ModalMessage(message)
	}
}

@Composable
private fun ProjectConflictDialog(
	prompt: ProjectConflictPromptState,
	onSwitchToWindow: () -> Unit,
	onOpenAsCopy: () -> Unit,
	onCancel: () -> Unit,
) {
	ModalDialogFrame(
		title = tr("project.conflict.title"),
		onDismiss = onCancel,
		width = 460.dp,
		onConfirm = onSwitchToWindow,
		footer = {
			CompactButton(text = tr("common.cancel"), onClick = onCancel)
			CompactButton(text = tr("project.conflict.openCopy"), onClick = onOpenAsCopy)
			CompactButton(text = tr("project.conflict.switch"), onClick = onSwitchToWindow, isPrimary = true)
		},
	) {
		ModalMessage(tr("project.conflict.message", prompt.file.fileName.toString(), prompt.owner.pid.toString()))
	}
}
