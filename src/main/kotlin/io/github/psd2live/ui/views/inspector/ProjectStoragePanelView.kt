/**
 * Dockable workspace inspector showing four-ledger storage breakdown, history persistence policy, and compaction actions.
 */
package io.github.psd2live.ui.views

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.components.CompactButton
import io.github.psd2live.ui.components.CompactCheckbox
import io.github.psd2live.ui.components.Divider
import io.github.psd2live.ui.components.LinearProgressIndicator
import io.github.psd2live.ui.components.Text
import io.github.psd2live.ui.components.chooseShallowCopyPath
import io.github.psd2live.ui.components.formatCompactionSize
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.state.HistoryCompactionAction
import io.github.psd2live.ui.state.PSD2LiveState
import io.github.psd2live.ui.state.PSD2LiveViewModel
import io.github.psd2live.ui.state.ProjectStorageLedgerSnapshot
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography

/**
 * Dockable workspace inspector providing four-ledger storage transparency for `.psd2live` projects:
 * 1. Current HEAD state (`source/`, `workspace.json`, live rasters, live rig objects)
 * 2. Embedded plugin packages (`plugins/` `.p2lplugin` archives)
 * 3. Persisted history & snapshots (`objects/`, `history/`, `refs/`, plus deleted historical rasters)
 * 4. Disposable acceleration caches (`cache/`)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProjectStoragePanelView(
	state: PSD2LiveState,
	viewModel: PSD2LiveViewModel,
	modifier: Modifier = Modifier,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val prefs by AppSettings.historyCompactionFlow.collectAsState()
	val hasProject = state.analysis != null
	val hasSavedArchive = !state.projectFile.isNullOrBlank()
	val ledger = state.projectStorageLedger
	val sessionUndoNodes = state.historySnapshot?.nodes?.size ?: 0
	val cardShape = RoundedCornerShape(Corners.Control)

	LaunchedEffect(state.projectFile, state.projectOpenGeneration) {
		if (hasSavedArchive) {
			viewModel.refreshProjectStorageLedger()
		}
	}

	Column(
		modifier = modifier
			.fillMaxSize()
			.background(colors.panelBackground)
			.verticalScroll(rememberScrollState())
			.padding(10.dp),
		verticalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.SpaceBetween,
		) {
			Column(modifier = Modifier.weight(1f)) {
				Text(
					text = tr("storage.panel.title"),
					style = typography.header,
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
				Text(
					text = state.projectFile ?: tr("storage.panel.unsavedHint"),
					style = typography.captionSmall,
					color = colors.textMuted,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
			CompactButton(
				text = tr("storage.action.refresh"),
				onClick = viewModel::refreshProjectStorageLedger,
				enabled = hasSavedArchive && !state.historyCompactionBusy,
				height = 22.dp,
			)
		}

		if (state.historyCompactionBusy) {
			LinearProgressIndicator(
				modifier = Modifier.fillMaxWidth().height(2.dp),
				color = colors.accent,
				backgroundColor = colors.controlBackground,
			)
		}

		// Summary & Stacked Four-Ledger Bar
		Column(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated, cardShape)
				.border(BorderStroke(1.dp, colors.border), cardShape)
				.padding(8.dp),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.SpaceBetween,
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					text = tr("storage.summary.archiveTotal"),
					style = typography.caption,
					color = colors.textMuted,
				)
				Text(
					text = if (ledger != null) {
						"${formatCompactionSize(ledger.archiveSizeBytes)} (v${ledger.formatVersion})"
					} else if (hasProject && state.projectHistorySizeBytes > 0L) {
						formatCompactionSize(state.projectHistorySizeBytes)
					} else {
						tr("storage.summary.notSaved")
					},
					style = typography.mono,
					color = colors.textPrimary,
				)
			}

			if (ledger != null) {
				StorageDistributionBar(
					ledger = ledger,
					headColor = colors.accent,
					pluginColor = colors.highlight,
					historyColor = colors.warning,
					cacheColor = colors.success,
					trackColor = colors.controlBackground,
				)
				Divider(color = colors.divider)
				StorageLedgerRow(
					title = tr("storage.ledger.head"),
					subtitle = tr("storage.ledger.head.desc"),
					bytes = ledger.headStateBytes,
					totalBytes = ledger.archiveSizeBytes,
					indicatorColor = colors.accent,
				)
				StorageLedgerRow(
					title = tr("storage.ledger.plugins"),
					subtitle = tr("storage.ledger.plugins.desc", ledger.embeddedPluginCount.toString()),
					bytes = ledger.embeddedPluginBytes,
					totalBytes = ledger.archiveSizeBytes,
					indicatorColor = colors.highlight,
				)
				StorageLedgerRow(
					title = tr("storage.ledger.history"),
					subtitle = tr(
						"storage.ledger.history.desc",
						ledger.historyNodeCount.toString(),
						ledger.milestoneCount.toString(),
						ledger.packCount.toString(),
					),
					bytes = ledger.persistedHistoryBytes,
					totalBytes = ledger.archiveSizeBytes,
					indicatorColor = colors.warning,
				)
				if (ledger.historicalRasterCount > 0) {
					Row(
						modifier = Modifier
							.fillMaxWidth()
							.background(colors.controlBackground, RoundedCornerShape(Corners.Control))
							.padding(horizontal = 8.dp, vertical = 5.dp),
						horizontalArrangement = Arrangement.SpaceBetween,
						verticalAlignment = Alignment.CenterVertically,
					) {
						Text(
							text = tr("storage.ledger.deletedRasters", ledger.historicalRasterCount.toString()),
							style = typography.captionSmall,
							color = colors.warning,
							modifier = Modifier.weight(1f),
						)
						Text(
							text = formatCompactionSize(ledger.historicalRasterBytes),
							style = typography.monoSmall,
							color = colors.warning,
						)
					}
				}
				StorageLedgerRow(
					title = tr("storage.ledger.cache"),
					subtitle = tr("storage.ledger.cache.desc", ledger.cacheEntryCount.toString()),
					bytes = ledger.cacheBytes,
					totalBytes = ledger.archiveSizeBytes,
					indicatorColor = colors.success,
				)
			} else {
				Text(
					text = if (hasProject) tr("storage.summary.saveToInspect") else tr("storage.summary.noProject"),
					style = typography.caption,
					color = colors.textMuted,
				)
			}
		}

		// Session Undo vs. Saved Milestones Policy
		Column(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated, cardShape)
				.border(BorderStroke(1.dp, colors.border), cardShape)
				.padding(8.dp),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.SpaceBetween,
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					text = tr("storage.policy.title"),
					style = typography.header,
					color = colors.textPrimary,
				)
				Text(
					text = tr("storage.policy.sessionSteps", sessionUndoNodes.toString()),
					style = typography.monoSmall,
					color = colors.textMuted,
				)
			}
			CompactCheckbox(
				checked = prefs.persistFullHistoryOnSave,
				onCheckedChange = { enabled ->
					AppSettings.historyCompaction = prefs.copy(persistFullHistoryOnSave = enabled)
				},
				label = tr("storage.policy.persistFullHistory"),
			)
			Text(
				text = if (prefs.persistFullHistoryOnSave) {
					tr("storage.policy.persistFullHistory.onDesc")
				} else {
					tr("storage.policy.persistFullHistory.offDesc")
				},
				style = typography.captionSmall,
				color = colors.textMuted,
			)
		}

		// One-Click Storage Governance Actions
		Column(
			modifier = Modifier
				.fillMaxWidth()
				.background(colors.panelElevated, cardShape)
				.border(BorderStroke(1.dp, colors.border), cardShape)
				.padding(8.dp),
			verticalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = tr("storage.actions.title"),
				style = typography.header,
				color = colors.textPrimary,
			)
			Text(
				text = tr("storage.actions.desc"),
				style = typography.captionSmall,
				color = colors.textMuted,
			)
			FlowRow(
				horizontalArrangement = Arrangement.spacedBy(6.dp),
				verticalArrangement = Arrangement.spacedBy(6.dp),
			) {
				CompactButton(
					text = tr("storage.action.purgeMilestones"),
					onClick = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.PURGE_TO_MILESTONES) },
					enabled = hasSavedArchive && !state.historyCompactionBusy,
					height = 22.dp,
				)
				CompactButton(
					text = tr("storage.action.clearCache"),
					onClick = { viewModel.triggerHistoryCompaction(HistoryCompactionAction.CLEAR_CACHE) },
					enabled = hasSavedArchive && !state.historyCompactionBusy && (ledger?.cacheBytes ?: 1L) > 0L,
					height = 22.dp,
				)
				CompactButton(
					text = tr("storage.action.saveCleanHead"),
					onClick = {
						chooseShallowCopyPath(state, null)?.let { target ->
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

@Composable
private fun StorageDistributionBar(
	ledger: ProjectStorageLedgerSnapshot,
	headColor: Color,
	pluginColor: Color,
	historyColor: Color,
	cacheColor: Color,
	trackColor: Color,
) {
	val sum = (ledger.headStateBytes + ledger.embeddedPluginBytes + ledger.persistedHistoryBytes + ledger.cacheBytes)
		.coerceAtLeast(1L).toFloat()
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(6.dp)
			.clip(RoundedCornerShape(3.dp))
			.background(trackColor),
	) {
		val segments = listOf(
			ledger.headStateBytes to headColor,
			ledger.embeddedPluginBytes to pluginColor,
			ledger.persistedHistoryBytes to historyColor,
			ledger.cacheBytes to cacheColor,
		).filter { it.first > 0L }
		for ((bytes, color) in segments) {
			Box(
				modifier = Modifier
					.weight((bytes.toFloat() / sum).coerceAtLeast(0.01f))
					.fillMaxHeight()
					.background(color),
			)
		}
	}
}

@Composable
private fun StorageLedgerRow(
	title: String,
	subtitle: String,
	bytes: Long,
	totalBytes: Long,
	indicatorColor: Color,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val sharePct = if (totalBytes > 0L) ((bytes.toDouble() / totalBytes.toDouble()) * 100.0).coerceIn(0.0, 100.0) else 0.0
	Row(
		modifier = Modifier.fillMaxWidth(),
		verticalAlignment = Alignment.CenterVertically,
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		Box(
			modifier = Modifier
				.height(14.dp)
				.clip(RoundedCornerShape(2.dp))
				.background(indicatorColor)
				.padding(horizontal = 2.dp),
		)
		Column(modifier = Modifier.weight(1f)) {
			Text(
				text = title,
				style = typography.body,
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			Text(
				text = subtitle,
				style = typography.captionSmall,
				color = colors.textMuted,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		}
		Spacer(Modifier.height(1.dp))
		Column(horizontalAlignment = Alignment.End) {
			Text(
				text = formatCompactionSize(bytes),
				style = typography.monoSmall,
				color = colors.textPrimary,
			)
			Text(
				text = "${"%.1f".format(java.util.Locale.ROOT, sharePct)}%",
				style = typography.monoSmall,
				color = colors.textMuted,
			)
		}
	}
}
