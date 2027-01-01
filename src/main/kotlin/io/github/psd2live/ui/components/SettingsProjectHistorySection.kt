/** Settings section for history compaction thresholds, retention policy, and quick compaction actions. */
package io.github.psd2live.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.HistoryCompactionAction
import io.github.psd2live.ui.state.HistoryCompactionPreferences
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.utils.NativeFilePicker
import java.awt.Window
import java.nio.file.Path
import kotlin.math.roundToInt

/**
 * Settings -> Project & History:
 * Configures non-blocking history compaction thresholds, retention policy, and quick compaction controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsProjectHistorySection(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	window: Window? = null,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val prefs by AppSettings.historyCompactionFlow.collectAsState()
	val hasProject = state.analysis != null
	val nodeCount = state.historySnapshot?.nodes?.size ?: 0
	val sizeBytes = state.projectHistorySizeBytes

	SettingsSectionDescription(tr("settings.history.desc"))

	SettingsGroup(tr("settings.history.group.thresholds")) {
		SettingsRow(
			label = tr("settings.history.compactionEnabled"),
			description = tr("settings.history.compactionEnabled.desc"),
		) {
			CompactCheckbox(
				checked = prefs.historyCompactionEnabled,
				onCheckedChange = { enabled ->
					AppSettings.historyCompaction = prefs.copy(historyCompactionEnabled = enabled)
				},
				label = tr("settings.history.compactionEnabled.label"),
			)
		}

		SettingsRow(
			label = tr("settings.history.stepThreshold"),
			description = tr("settings.history.stepThreshold.desc"),
		) {
			CompactNumberSpinner(
				value = prefs.historyStepThreshold.toDouble(),
				onValueChange = { value ->
					sanitizeCompactionSpinnerInt(value, 0..HistoryCompactionPreferences.MAX_STEP_THRESHOLD)?.let { safe ->
						AppSettings.historyCompaction = prefs.copy(historyStepThreshold = safe)
					}
				},
				min = 0.0,
				max = HistoryCompactionPreferences.MAX_STEP_THRESHOLD.toDouble(),
				step = 50.0,
				decimals = 0,
				unit = tr("settings.history.unit.steps"),
				enabled = prefs.historyCompactionEnabled,
				modifier = Modifier.width(164.dp),
			)
		}

		SettingsRow(
			label = tr("settings.history.sizeThresholdMb"),
			description = tr("settings.history.sizeThresholdMb.desc"),
		) {
			CompactNumberSpinner(
				value = prefs.historySizeThresholdMb.toDouble(),
				onValueChange = { value ->
					sanitizeCompactionSpinnerInt(value, 0..HistoryCompactionPreferences.MAX_SIZE_THRESHOLD_MB)?.let { safe ->
						AppSettings.historyCompaction = prefs.copy(historySizeThresholdMb = safe)
					}
				},
				min = 0.0,
				max = HistoryCompactionPreferences.MAX_SIZE_THRESHOLD_MB.toDouble(),
				step = 50.0,
				decimals = 0,
				unit = "MB",
				enabled = prefs.historyCompactionEnabled,
				modifier = Modifier.width(164.dp),
			)
		}
	}

	SettingsGroup(tr("settings.history.group.retention")) {
		SettingsRow(
			label = tr("settings.history.hotKeepSteps"),
			description = tr("settings.history.hotKeepSteps.desc"),
		) {
			CompactNumberSpinner(
				value = prefs.historyHotKeepSteps.toDouble(),
				onValueChange = { value ->
					sanitizeCompactionSpinnerInt(
						value,
						HistoryCompactionPreferences.MIN_HOT_KEEP_STEPS..HistoryCompactionPreferences.MAX_HOT_KEEP_STEPS,
					)?.let { safe ->
						AppSettings.historyCompaction = prefs.copy(historyHotKeepSteps = safe)
					}
				},
				min = HistoryCompactionPreferences.MIN_HOT_KEEP_STEPS.toDouble(),
				max = HistoryCompactionPreferences.MAX_HOT_KEEP_STEPS.toDouble(),
				step = 50.0,
				decimals = 0,
				unit = tr("settings.history.unit.steps"),
				modifier = Modifier.width(164.dp),
			)
		}

		SettingsRow(
			label = tr("settings.history.reflogRetentionDays"),
			description = tr("settings.history.reflogRetentionDays.desc"),
		) {
			CompactNumberSpinner(
				value = prefs.historyReflogRetentionDays.toDouble(),
				onValueChange = { value ->
					sanitizeCompactionSpinnerInt(value, 0..HistoryCompactionPreferences.MAX_REFLOG_RETENTION_DAYS)?.let { safe ->
						AppSettings.historyCompaction = prefs.copy(historyReflogRetentionDays = safe)
					}
				},
				min = 0.0,
				max = HistoryCompactionPreferences.MAX_REFLOG_RETENTION_DAYS.toDouble(),
				step = 5.0,
				decimals = 0,
				unit = tr("settings.history.unit.days"),
				modifier = Modifier.width(164.dp),
			)
		}
	}

	SettingsGroup(tr("settings.history.group.current")) {
		SettingsRow(tr("settings.history.currentStats")) {
			val statsText = if (hasProject) {
				tr("settings.history.currentStats.value", nodeCount.toString(), formatCompactionSize(sizeBytes))
			} else {
				tr("settings.history.currentStats.none")
			}
			Text(
				text = statsText,
				style = typography.monoSmall.copy(fontSize = 11.sp),
				color = if (hasProject) colors.textPrimary else colors.textMuted,
			)
		}

		SettingsRow(
			label = tr("settings.history.quickActions"),
			description = tr("settings.history.quickActions.desc"),
		) {
			FlowRow(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactButton(
					text = tr("history.compaction.action.repack"),
					onClick = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.REPACK) },
					enabled = hasProject && !state.historyCompactionBusy,
					height = 22.dp,
				)
				CompactButton(
					text = tr("history.compaction.action.prune"),
					onClick = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.PRUNE_BRANCHES) },
					enabled = hasProject && !state.historyCompactionBusy,
					height = 22.dp,
				)
				CompactButton(
					text = tr("history.compaction.action.squash"),
					onClick = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.SQUASH_COLD) },
					enabled = hasProject && !state.historyCompactionBusy,
					height = 22.dp,
				)
				CompactButton(
					text = tr("history.compaction.action.shallowSave"),
					onClick = {
						chooseShallowCopyPath(state, window)?.let { target ->
							viewModel.triggerHistoryCompaction(HistoryCompactionAction.SHALLOW_SAVE, target)
						}
					},
					enabled = hasProject && !state.historyCompactionBusy,
					height = 22.dp,
				)
			}
		}
	}
}

internal fun chooseShallowCopyPath(state: PSD2LiveState, window: Window?): Path? {
	val current = state.projectFile?.let(Path::of)
	val stem = current?.fileName?.toString()?.removeSuffix(".psd2live")
		?: state.projectSourceName?.substringBeforeLast('.')
		?: "project"
	val suggestedName = "$stem-shallow.psd2live"
	val initialDir = current?.parent?.toString()
	val picked = NativeFilePicker.chooseSaveProjectFile(window, suggestedName, initialDir)?.takeIf(String::isNotBlank)
		?: return null
	return Path.of(picked).toAbsolutePath().normalize()
}

internal fun sanitizeCompactionSpinnerInt(value: Double, range: IntRange): Int? {
	if (!value.isFinite()) return null
	val rounded = value.coerceIn(range.first.toDouble(), range.last.toDouble()).roundToInt()
	return rounded.coerceIn(range)
}

internal fun formatCompactionSize(bytes: Long): String {
	val safe = bytes.coerceAtLeast(0L)
	return when {
		safe >= 1024L * 1024L * 1024L -> "%.2f GB".format(safe / (1024.0 * 1024.0 * 1024.0))
		safe >= 1024L * 1024L -> "%.1f MB".format(safe / (1024.0 * 1024.0))
		safe >= 1024L -> "%.1f KB".format(safe / 1024.0)
		else -> "$safe B"
	}
}
