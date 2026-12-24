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
	onConvertToV3: (keepBackup: Boolean) -> Unit,
	onOpenCompatibility: () -> Unit,
	onCancel: () -> Unit,
	onExecuteMigration: (path: ProjectMigrationPath, keepBackup: Boolean) -> Unit = { path, keepBackup ->
		if (path == ProjectMigrationPath.READ_ONLY_INSPECT) onOpenCompatibility() else onConvertToV3(keepBackup)
	},
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	var selectedPath by remember(prompt.file, prompt.detectedVersion) { mutableStateOf(prompt.selectedPath) }
	var keepBackup by remember(prompt.file, prompt.detectedVersion) { mutableStateOf(true) }

	ModalDialogFrame(
		title = tr("project.migration.title"),
		subtitle = tr("project.migration.subtitle", prompt.fileName, "v${prompt.detectedVersion}"),
		onDismiss = onCancel,
		dismissible = !prompt.inProgress,
		tone = ModalTone.NONE,
		width = 540.dp,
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
					if (selectedPath == ProjectMigrationPath.READ_ONLY_INSPECT) {
						"project.migration.pathD.confirm"
					} else {
						"project.migration.convertNow"
					},
				),
				onClick = { onExecuteMigration(selectedPath, keepBackup) },
				enabled = !prompt.inProgress,
				isPrimary = true,
			)
		},
	) {
		ModalMessage(tr("project.migration.description", "v${prompt.detectedVersion}"))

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
