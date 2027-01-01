/**
 * Bottom status bar displaying active selection or task progress, window switcher, and UI scale controls.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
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
import io.github.psd2live.ui.CanvasStatusTone
import io.github.psd2live.ui.components.AppDropdownMenu
import io.github.psd2live.ui.components.AppMenuHeader
import io.github.psd2live.ui.components.AppMenuItem
import io.github.psd2live.ui.components.AppMenuSeparator
import io.github.psd2live.ui.components.CompactIconButton
import io.github.psd2live.ui.components.IconChevron
import io.github.psd2live.ui.components.IconClose
import io.github.psd2live.ui.components.LinearProgressIndicator
import io.github.psd2live.ui.components.ProjectSaveIndicator
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.UiScalePresets
import io.github.psd2live.ui.components.uiScaleLabel
import io.github.psd2live.ui.state.CanvasMode
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ShortcutAction
import io.github.psd2live.ui.state.TaskProgress
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import io.github.psd2live.ui.theme.handCursor
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun StatusBar(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
	task: TaskProgress? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val editor = viewModel.canvasEditor
	// Read editor snapshot fields so tool/selection changes recompose this bar.
	val editorMessage = if (task == null && state.activeCanvas.mode == CanvasMode.EDIT) {
		editor.statusBarMessage(state.selectedLayerId, state.selectedDeformerId)
	} else {
		null
	}
	val statusText = task?.text ?: editorMessage?.text ?: state.statusText.ifBlank { tr("status.ready") }
	val statusColor = when (editorMessage?.tone) {
		CanvasStatusTone.ERROR -> colors.error
		CanvasStatusTone.WARNING -> colors.warning
		CanvasStatusTone.NORMAL -> colors.textPrimary
		null -> colors.textPrimary
	}

	Row(
		modifier = modifier
			.fillMaxWidth()
			.height(24.dp)
			.padding(horizontal = 8.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		// One line here; the whole message (a failed edit's cause can run long) on hover.
		TooltipArea(
			tooltip = { Box(Modifier.widthIn(max = 720.dp)) { ParameterTooltip(statusText) } },
			modifier = Modifier.weight(1f),
			delayMillis = Motion.TooltipDelay,
		) {
			Text(
				text = statusText,
				style = typography.caption.copy(fontSize = 11.sp),
				color = statusColor,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}

		viewModel.projectSaveFeedback(state)?.let { feedback ->
			Spacer(Modifier.width(12.dp))
			ProjectSaveIndicator(feedback, viewModel::retryRecoveryPersistence)
		}

		if (task != null) {
			Spacer(Modifier.width(12.dp))
			Row(
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(6.dp),
			) {
				if (task.fraction != null) {
					Text(
						text = "%3d%%".format((task.fraction * 100).toInt()),
						style = typography.monoSmall.copy(fontSize = 10.sp),
						color = colors.accent,
					)
					LinearProgressIndicator(
						progress = task.fraction,
						modifier = Modifier.width(140.dp).height(5.dp),
						color = colors.accent,
						backgroundColor = colors.controlBackground,
					)
				} else {
					LinearProgressIndicator(
						modifier = Modifier.width(140.dp).height(5.dp),
						color = colors.accent,
						backgroundColor = colors.controlBackground,
					)
				}
				if (task.canCancelBake) {
					CompactIconButton(onClick = viewModel::cancelSimulationBake, tooltip = tr("sim.cancelBake"), size = 18.dp) {
						IconClose(modifier = Modifier.size(9.dp), tint = colors.textPrimary)
					}
				}
			}
		}

		if (state.runningInstances.size > 1) {
			Spacer(Modifier.width(10.dp))
			Box {
				var showWindowsMenu by remember { mutableStateOf(false) }
				Row(
					modifier = Modifier
						.height(18.dp)
						.background(colors.controlBackground, RoundedCornerShape(3.dp))
						.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(3.dp))
						.clickable { showWindowsMenu = true }
						.handCursor()
						.padding(horizontal = 6.dp),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.spacedBy(4.dp),
				) {
					Text(
						text = tr("statusbar.windows", state.runningInstances.size),
						style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
						color = colors.textPrimary,
					)
					IconChevron(
						expanded = showWindowsMenu,
						modifier = Modifier.size(8.dp),
						tint = colors.textMuted,
					)
				}
				AppDropdownMenu(
					expanded = showWindowsMenu,
					onDismissRequest = { showWindowsMenu = false },
				) {
					AppMenuHeader(tr("statusbar.windows.header"))
					state.runningInstances.forEach { inst ->
						val name = inst.projectName ?: tr("statusbar.windows.emptyProject")
						val portText = inst.mcpPort?.let { " · MCP :$it" }.orEmpty()
						val label = if (inst.isCurrent) {
							"$name (${tr("statusbar.windows.current")})$portText"
						} else {
							"$name$portText"
						}
						AppMenuItem(
							text = label,
							enabled = !inst.isCurrent,
							onClick = {
								showWindowsMenu = false
								viewModel.focusRunningInstance(inst)
							},
						)
					}
					AppMenuSeparator()
					AppMenuItem(
						text = tr("menu.file.newWindow"),
						onClick = {
							showWindowsMenu = false
							viewModel.launchNewWindow()
						},
					)
				}
			}
		}

		Spacer(Modifier.width(10.dp))

		// UI scale chip — same AppMenu* language as the View menu / tab-strip dropdowns.
		Box {
			var showZoomMenu by remember { mutableStateOf(false) }
			val pct = (state.uiScale * 100).roundToInt()
			val keymap = state.keymap
			Row(
				modifier = Modifier
					.height(18.dp)
					.background(colors.controlBackground, RoundedCornerShape(3.dp))
					.border(BorderStroke(1.dp, colors.border), RoundedCornerShape(3.dp))
					.clickable { showZoomMenu = true }
					.handCursor()
					.padding(horizontal = 6.dp),
				verticalAlignment = Alignment.CenterVertically,
				horizontalArrangement = Arrangement.spacedBy(4.dp),
			) {
				Text(
					text = "$pct%",
					style = typography.monoSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
				)
				IconChevron(
					expanded = showZoomMenu,
					modifier = Modifier.size(8.dp),
					tint = colors.textMuted,
				)
			}

			AppDropdownMenu(
				expanded = showZoomMenu,
				onDismissRequest = { showZoomMenu = false },
			) {
				AppMenuHeader(tr("menu.view.category.zoom"))
				AppMenuItem(
					text = tr("menu.view.zoomIn"),
					shortcut = keymap.labelFor(ShortcutAction.ZOOM_IN),
					onClick = { showZoomMenu = false; viewModel.zoomIn() },
				)
				AppMenuItem(
					text = tr("menu.view.zoomOut"),
					shortcut = keymap.labelFor(ShortcutAction.ZOOM_OUT),
					onClick = { showZoomMenu = false; viewModel.zoomOut() },
				)
				AppMenuItem(
					text = tr("menu.view.zoomReset"),
					shortcut = keymap.labelFor(ShortcutAction.ZOOM_RESET),
					onClick = { showZoomMenu = false; viewModel.resetZoom() },
				)

				AppMenuSeparator()
				AppMenuHeader(tr("menu.view.uiScale"))
				UiScalePresets.forEach { scale ->
					AppMenuItem(
						text = uiScaleLabel(scale),
						isChecked = state.uiScale == scale,
						onClick = { showZoomMenu = false; viewModel.setUiScale(scale) },
					)
				}

				AppMenuSeparator()
				AppMenuItem(
					text = tr("dialog.settings.title") + "…",
					shortcut = keymap.labelFor(ShortcutAction.OPEN_SETTINGS),
					onClick = { showZoomMenu = false; viewModel.openSettings() },
				)
			}
		}
	}
}
