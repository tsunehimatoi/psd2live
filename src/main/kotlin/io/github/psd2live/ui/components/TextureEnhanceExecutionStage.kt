/**
 * Execution and runtime-install progress views for the texture enhance workspace page.
 */
package io.github.psd2live.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import io.github.psd2live.application.assetbridge.AssetRuntimeInstaller
import io.github.psd2live.application.assetbridge.RuntimeInstallPhase
import io.github.psd2live.application.assetbridge.RuntimeInstallProgress
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.TextureEnhanceController
import io.github.psd2live.ui.state.TextureEnhanceUiState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable
internal fun RichInstallProgressPanel(
	progress: Float,
	status: String,
	detail: RuntimeInstallProgress?,
	onCancel: () -> Unit,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val pct = (progress.coerceIn(0f, 1f) * 100f).roundToInt()
	val phaseText = detail?.let { tr(installPhaseKey(it.phase)) }
		?: status.ifBlank { tr("enhance.ncnn.installing") }

	EnhanceSubCard(padding = 8.dp, spacing = 5.dp, backgroundAlpha = 0.55f) {
		Row(
			modifier = Modifier.fillMaxWidth(),
			verticalAlignment = Alignment.CenterVertically,
			horizontalArrangement = Arrangement.spacedBy(6.dp),
		) {
			Text(
				text = phaseText,
				style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.textPrimary,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
				modifier = Modifier.weight(1f),
			)
			Text(
				text = "$pct%",
				style = typography.monoSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
				color = colors.accent,
			)
			CompactButton(tr("action.cancel"), onClick = onCancel, height = 20.dp)
		}

		EnhanceProgressBar(progress = progress, height = 7.dp)

		// Detailed live telemetry: bytes / total · speed · ETA · mirror
		val telemetry = buildList {
			if (detail != null && (detail.bytesDownloaded > 0L || detail.totalBytes > 0L)) {
				val downloadedStr = AssetRuntimeInstaller.formatBytes(detail.bytesDownloaded)
				val sizeStr = if (detail.totalBytes > 0L) "$downloadedStr / ${AssetRuntimeInstaller.formatBytes(detail.totalBytes)}" else downloadedStr
				add(sizeStr)
			}
			if (detail != null && detail.speedBytesPerSec > 0L) {
				add(AssetRuntimeInstaller.formatSpeed(detail.speedBytesPerSec))
			}
			val etaStr = TextureEnhanceController.formatEta(detail?.etaSeconds)
			if (etaStr.isNotEmpty()) {
				add(tr("enhance.local.eta", etaStr))
			}
			detail?.currentMirror?.takeIf { it.isNotBlank() }?.let(::add)
		}
		val subtitle = if (telemetry.isNotEmpty()) telemetry.joinToString(" · ") else status
		if (subtitle.isNotBlank()) {
			Text(
				text = subtitle,
				style = typography.monoSmall.copy(fontSize = 9.5.sp),
				color = colors.textMuted,
				maxLines = 2,
				overflow = TextOverflow.Ellipsis,
			)
		}
	}
}

@Composable
internal fun ColumnScope.RunningStageView(
	ui: TextureEnhanceUiState,
) {
	val colors = LocalToolColors.current
	val typography = LocalToolTypography.current
	val progress = ui.progress
	var elapsedSec by remember(ui.runStartedAtMs) { mutableStateOf(0L) }
	LaunchedEffect(ui.runStartedAtMs) {
		while (true) {
			elapsedSec = ((System.currentTimeMillis() - ui.runStartedAtMs).coerceAtLeast(0L)) / 1000L
			delay(500)
		}
	}

	Column(
		modifier = Modifier.weight(1f).fillMaxWidth(),
		verticalArrangement = Arrangement.spacedBy(10.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		Column(
			modifier = Modifier
				.widthIn(max = 640.dp)
				.fillMaxWidth()
				.background(colors.panelElevated, RoundedCornerShape(Corners.Panel))
				.border(1.dp, colors.border, RoundedCornerShape(Corners.Panel))
				.padding(16.dp),
			verticalArrangement = Arrangement.spacedBy(10.dp),
		) {
			val overall = (progress?.overallProgress ?: 0f).coerceIn(0f, 1f)
			Row(
				modifier = Modifier.fillMaxWidth(),
				horizontalArrangement = Arrangement.SpaceBetween,
				verticalAlignment = Alignment.CenterVertically,
			) {
				Text(
					text = tr(
						"enhance.running.counter",
						progress?.completedCount ?: 0,
						progress?.totalCount ?: 0,
					),
					style = typography.title.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
					color = colors.textPrimary,
				)
				Text(
					text = "${(overall * 100f).roundToInt()}% · ${elapsedSec}s",
					style = typography.monoSmall.copy(fontSize = 11.sp),
					color = colors.textMuted,
				)
			}

			EnhanceProgressBar(progress = overall, height = 8.dp)

			val itemLabel = progress?.currentDisplayName.orEmpty()
			if (itemLabel.isNotBlank()) {
				Text(
					text = tr("enhance.running.currentItem", itemLabel),
					style = typography.body.copy(fontSize = 11.5.sp),
					color = colors.textPrimary,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
			}
			val statusMsg = progress?.statusMessage.orEmpty()
			if (statusMsg.isNotBlank()) {
				Text(
					text = statusMsg,
					style = typography.caption.copy(fontSize = 10.5.sp),
					color = colors.textMuted,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
				)
			}
		}
	}
}

private fun installPhaseKey(phase: RuntimeInstallPhase): String = when (phase) {
	RuntimeInstallPhase.DETECTING_HARDWARE -> "enhance.local.phase.detecting"
	RuntimeInstallPhase.PROBING_MIRROR -> "enhance.local.phase.probing"
	RuntimeInstallPhase.DOWNLOADING -> "enhance.local.phase.downloading"
	RuntimeInstallPhase.VERIFYING -> "enhance.local.phase.verifying"
	RuntimeInstallPhase.EXTRACTING -> "enhance.local.phase.extracting"
	RuntimeInstallPhase.DONE -> "enhance.local.phase.done"
	RuntimeInstallPhase.FAILED -> "enhance.local.phase.failed"
}
