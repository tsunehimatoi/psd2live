package io.github.psd2live.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.HistoryCompactionAction
import io.github.psd2live.ui.state.HistoryCompactionAlert
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.SettingsTopic
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Motion
import java.awt.Window

/**
 * Non-blocking workspace strip shown above the status bar when an open project's history exceeds
 * configured step or size thresholds. Never blocks canvas editing or silently drops history.
 */
@Composable
internal fun HistoryCompactionBanner(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	window: Window? = null,
	modifier: Modifier = Modifier,
) {
	val prefs by AppSettings.historyCompactionFlow.collectAsState()
	val nodeCount = state.historySnapshot?.nodes?.size ?: 0
	val alert = if (state.analysis != null && state.historyCompactionBannerDismissedGeneration != state.projectOpenGeneration) {
		prefs.evaluate(nodeCount, state.projectHistorySizeBytes)
	} else {
		null
	}

	AnimatedVisibility(
		visible = alert != null,
		modifier = modifier.fillMaxWidth(),
		enter = fadeIn(tween(Motion.Fade, easing = FastOutSlowInEasing)) +
			expandVertically(tween(Motion.Fold, easing = FastOutSlowInEasing)),
		exit = fadeOut(tween(Motion.Instant, easing = FastOutLinearInEasing)) +
			shrinkVertically(tween(Motion.Instant, easing = FastOutLinearInEasing)),
	) {
		if (alert != null) {
			HistoryCompactionStripContent(
				alert = alert,
				busy = state.historyCompactionBusy,
				onRepack = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.REPACK) },
				onPrune = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.PRUNE_BRANCHES) },
				onSquash = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.SQUASH_COLD) },
				onShallowSave = {
					chooseShallowCopyPath(state, window)?.let { target ->
						viewModel.triggerHistoryCompaction(HistoryCompactionAction.SHALLOW_SAVE, target)
					}
				},
				onOpenSettings = { viewModel.openSettings(SettingsTopic.PROJECT_HISTORY) },
				onDismiss = viewModel::dismissHistoryCompactionBanner,
			)
		}
	}
}

internal fun compactionBannerMessage(alert: HistoryCompactionAlert): String = when {
	alert.exceedsSteps && alert.exceedsSize -> tr(
		"history.compaction.banner.both",
		alert.nodeCount.toString(),
		alert.preferences.historyStepThreshold.toString(),
		formatCompactionSize(alert.estimatedSizeBytes),
		"${alert.preferences.historySizeThresholdMb} MB",
	)
	alert.exceedsSteps -> tr(
		"history.compaction.banner.steps",
		alert.nodeCount.toString(),
		alert.preferences.historyStepThreshold.toString(),
	)
	else -> tr(
		"history.compaction.banner.size",
		formatCompactionSize(alert.estimatedSizeBytes),
		"${alert.preferences.historySizeThresholdMb} MB",
	)
}

@Composable
private fun HistoryCompactionStripContent(
	alert: HistoryCompactionAlert,
	busy: Boolean,
	onRepack: () -> Unit,
	onPrune: () -> Unit,
	onSquash: () -> Unit,
	onShallowSave: () -> Unit,
	onOpenSettings: () -> Unit,
	onDismiss: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val shape = RoundedCornerShape(Corners.Control)

	Column(
		modifier = Modifier
			.fillMaxWidth()
			.padding(top = 4.dp)
			.background(colors.panelElevated, shape)
			.border(BorderStroke(1.dp, colors.warning.copy(alpha = 0.55f)), shape),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.padding(horizontal = 8.dp, vertical = 4.dp),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			IconInfo(modifier = Modifier.size(13.dp), tint = colors.warning)
			Text(
				text = compactionBannerMessage(alert),
				style = typography.caption,
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			CompactButton(
				text = tr("history.compaction.action.repack"),
				onClick = onRepack,
				enabled = !busy,
				height = 20.dp,
			)
			CompactButton(
				text = tr("history.compaction.action.prune"),
				onClick = onPrune,
				enabled = !busy,
				height = 20.dp,
			)
			CompactButton(
				text = tr("history.compaction.action.squash"),
				onClick = onSquash,
				enabled = !busy,
				height = 20.dp,
			)
			CompactButton(
				text = tr("history.compaction.action.shallowSave"),
				onClick = onShallowSave,
				enabled = !busy,
				height = 20.dp,
			)
			CompactButton(
				text = tr("history.compaction.action.settings"),
				onClick = onOpenSettings,
				enabled = !busy,
				height = 20.dp,
			)
			CompactIconButton(
				onClick = onDismiss,
				enabled = !busy,
				size = 20.dp,
				tooltip = tr("history.compaction.banner.dismiss"),
			) {
				IconClose(modifier = Modifier.size(9.dp), tint = colors.textMuted)
			}
		}
		if (busy) {
			LinearProgressIndicator(
				modifier = Modifier.fillMaxWidth().height(2.dp),
				color = colors.accent,
				backgroundColor = colors.controlBackground,
			)
		}
	}
}
