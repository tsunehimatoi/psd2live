/** Open-time gateway dialog for migrating or solidifying legacy .psd2live project files. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import io.github.psd2live.migration.ProjectMigrationPath
import io.github.psd2live.ui.state.LegacyMigrationPromptState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography

/**
 * Open-time explicit migration gateway shown when opening a legacy or unsolidified `.psd2live` project.
 * Presents four transparent migration paths (A: Lossless solidify, B: Modern recompute, C: Pure IR, D: Read-only)
 * with `.bak.psd2live` backup protection enabled by default.
 */
@Composable
internal fun LegacyProjectMigrationDialog(
	prompt: LegacyMigrationPromptState,
	onCancel: () -> Unit,
	onExecuteMigration: (path: ProjectMigrationPath, keepBackup: Boolean) -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var selectedPath by remember(prompt.file, prompt.detectedVersion, prompt.requiresSolidification) {
		mutableStateOf(prompt.selectedPath)
	}
	var keepBackup by remember(prompt.file, prompt.detectedVersion, prompt.requiresSolidification) {
		mutableStateOf(true)
	}

	val dialogTitle = tr(
		if (prompt.isLegacyContainer) "project.migration.title" else "project.migration.solidify.title",
	)
	val dialogDescription = if (prompt.isLegacyContainer) {
		tr("project.migration.description", "v${prompt.detectedVersion}")
	} else {
		tr("project.migration.solidify.description")
	}

	ModalDialogFrame(
		title = dialogTitle,
		subtitle = tr("project.migration.subtitle", prompt.fileName, "v${prompt.detectedVersion}"),
		onDismiss = onCancel,
		dismissible = !prompt.inProgress,
		tone = ModalTone.NONE,
		width = 560.dp,
		bodySpacing = 10.dp,
		onConfirm = {
			if (!prompt.inProgress) onExecuteMigration(selectedPath, keepBackup)
		},
		footerStart = {
			CompactButton(
				text = tr("action.cancel"),
				onClick = onCancel,
				enabled = true,
			)
		},
		footer = {
			CompactButton(
				text = tr("project.migration.openCompat"),
				onClick = { onExecuteMigration(ProjectMigrationPath.READ_ONLY_INSPECT, false) },
				enabled = !prompt.inProgress,
			)
			CompactButton(
				text = tr(
					when {
						selectedPath == ProjectMigrationPath.READ_ONLY_INSPECT -> "project.migration.pathD.confirm"
						prompt.isLegacyContainer -> "project.migration.convertNow"
						else -> "project.migration.solidify.confirm"
					},
				),
				onClick = { onExecuteMigration(selectedPath, keepBackup) },
				enabled = !prompt.inProgress,
				isPrimary = true,
			)
		},
	) {
		ModalMessage(dialogDescription)

		Column(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
				.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(Corners.Control))
				.padding(10.dp),
			verticalArrangement = Arrangement.spacedBy(8.dp),
		) {
			Text(
				text = tr("project.migration.paths.heading"),
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textMuted,
			)

			val pathSpecs = listOf(
				Triple(ProjectMigrationPath.LOSSLESS_SOLIDIFY, "project.migration.pathA.title", "project.migration.pathA.desc"),
				Triple(ProjectMigrationPath.RECOMPUTE_MODERN, "project.migration.pathB.title", "project.migration.pathB.desc"),
				Triple(ProjectMigrationPath.IMPORT_PURE_IR, "project.migration.pathC.title", "project.migration.pathC.desc"),
				Triple(ProjectMigrationPath.READ_ONLY_INSPECT, "project.migration.pathD.title", "project.migration.pathD.desc"),
			)
			for ((path, titleKey, descKey) in pathSpecs) {
				Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
					CompactRadioButton(
						selected = selectedPath == path,
						onClick = { selectedPath = path },
						enabled = !prompt.inProgress,
						label = tr(titleKey),
					)
					Text(
						text = tr(descKey),
						style = typography.captionSmall.copy(lineHeight = 14.sp),
						color = colors.textMuted,
						modifier = Modifier.padding(start = 24.dp),
					)
					if (path == ProjectMigrationPath.RECOMPUTE_MODERN && selectedPath == ProjectMigrationPath.RECOMPUTE_MODERN) {
						Column(
							modifier = Modifier
								.fillMaxWidth()
								.padding(start = 24.dp, top = 4.dp)
								.background(colors.panelBackground, RoundedCornerShape(Corners.Control))
								.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(Corners.Control))
								.padding(8.dp),
							verticalArrangement = Arrangement.spacedBy(3.dp),
						) {
							val preview = prompt.recomputePreview
							when {
								prompt.recomputePreviewLoading -> {
									Text(
										text = tr("project.migration.pathB.previewLoading"),
										style = typography.captionSmall.copy(lineHeight = 14.sp),
										color = colors.textMuted,
									)
								}
								preview != null -> {
									Text(
										text = tr(
											"project.migration.pathB.previewSummary",
											preview.affectedLayerIds.size,
											preview.modifierCount,
										),
										style = typography.captionSmall.copy(fontWeight = FontWeight.Medium, lineHeight = 14.sp),
										color = colors.textPrimary,
									)
									if (preview.exactMatch && preview.changedFields.isEmpty() && preview.droppedDriftCount == 0) {
										Text(
											text = tr("project.migration.pathB.previewExact"),
											style = typography.captionSmall.copy(lineHeight = 14.sp),
											color = colors.textMuted,
										)
									} else {
										if (preview.changedFields.isNotEmpty()) {
											Text(
												text = tr("project.migration.pathB.previewChanges", preview.changedFields.joinToString(", ")),
												style = typography.captionSmall.copy(lineHeight = 14.sp),
												color = colors.warning,
											)
										}
										if (preview.droppedDriftCount > 0) {
											Text(
												text = tr("project.migration.pathB.previewDrift", preview.droppedDriftCount),
												style = typography.captionSmall.copy(lineHeight = 14.sp),
												color = colors.warning,
											)
										}
									}
								}
								else -> {
									Text(
										text = tr("project.migration.pathB.previewDeferred"),
										style = typography.captionSmall.copy(lineHeight = 14.sp),
										color = colors.textMuted,
									)
								}
							}
						}
					}
				}
			}
		}

		if (selectedPath != ProjectMigrationPath.READ_ONLY_INSPECT) {
			Column(
				modifier = Modifier
					.fillMaxWidth()
					.background(colors.inputBackground, RoundedCornerShape(Corners.Control))
					.border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(Corners.Control))
					.padding(10.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				Text(
					text = tr("project.migration.oldFileHandling"),
					style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textMuted,
				)

				Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
					CompactRadioButton(
						selected = keepBackup,
						onClick = { keepBackup = true },
						enabled = !prompt.inProgress,
						label = tr("project.migration.keepBackup", prompt.canonicalBakFileName),
					)
					Text(
						text = tr("project.migration.keepBackup.desc"),
						style = typography.captionSmall.copy(lineHeight = 14.sp),
						color = colors.textMuted,
						modifier = Modifier.padding(start = 24.dp),
					)
				}

				Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
					CompactRadioButton(
						selected = !keepBackup,
						onClick = { keepBackup = false },
						enabled = !prompt.inProgress,
						label = tr("project.migration.cleanupOld"),
					)
					Text(
						text = tr("project.migration.cleanupOld.desc"),
						style = typography.captionSmall.copy(lineHeight = 14.sp),
						color = colors.textMuted,
						modifier = Modifier.padding(start = 24.dp),
					)
				}
			}
		} else {
			Text(
				text = tr("project.migration.compatHint"),
				style = typography.captionSmall.copy(lineHeight = 14.sp),
				color = colors.textMuted,
			)
		}

		if (prompt.inProgress) {
			Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
				Row(
					modifier = Modifier.fillMaxWidth(),
					verticalAlignment = Alignment.CenterVertically,
					horizontalArrangement = Arrangement.SpaceBetween,
				) {
					Text(
						text = tr("project.migration.converting"),
						style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
						color = colors.accent,
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
					)
					if (prompt.progress > 0f) {
						Text(
							text = "${(prompt.progress.coerceIn(0f, 1f) * 100f).toInt()}%",
							style = typography.monoSmall,
							color = colors.textMuted,
						)
					}
				}
				if (prompt.progress > 0f) {
					LinearProgressIndicator(
						progress = prompt.progress.coerceIn(0f, 1f),
						modifier = Modifier.fillMaxWidth().height(4.dp),
						color = colors.accent,
						backgroundColor = colors.controlBackground,
					)
				} else {
					LinearProgressIndicator(
						modifier = Modifier.fillMaxWidth().height(4.dp),
						color = colors.accent,
						backgroundColor = colors.controlBackground,
					)
				}
			}
		}

		prompt.errorMessage?.takeIf { it.isNotBlank() }?.let { error ->
			Text(
				text = tr("project.migration.failed", error),
				style = typography.caption.copy(fontSize = 11.sp, lineHeight = 15.sp),
				color = colors.error,
			)
		}
	}
}
