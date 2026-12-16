package io.github.psd2live.ui.views

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import io.github.psd2live.core.CubismSdkInstaller
import io.github.psd2live.core.P2lrtPreviewSession
import io.github.psd2live.core.PreviewBackend
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.AppSettings
import io.github.psd2live.ui.utils.DesktopUtils
import io.github.psd2live.ui.views.texture.FloatingMenu
import io.github.psd2live.ui.views.texture.FloatingMenuDivider
import io.github.psd2live.ui.views.texture.FloatingMenuRadio
import io.github.psd2live.ui.views.texture.FloatingMenuRow
import io.github.psd2live.ui.views.texture.FloatingMenuSection
import io.github.psd2live.ui.views.texture.FloatingMenuSwitch

/**
 * The preview's settings, rising from its status pill: which runtime draws it (`p2lrt` by default, or optional
 * user-installed Live2D Cubism SDK comparison), the p2lrt runtime's advanced mode, and the frame rate cap.
 */
@Composable
internal fun PreviewSettingsMenu(
	expanded: Boolean,
	onDismiss: () -> Unit,
	backend: PreviewBackend,
	onBackend: (PreviewBackend) -> Unit,
	advanced: Boolean,
	frameRate: Int,
	onInstallCubism: (() -> Unit)? = null,
) {
	val cubismStatus by CubismSdkInstaller.statusFlow.collectAsState()
	FloatingMenu(expanded, onDismiss, width = 258.dp, alignment = Alignment.BottomStart, rise = true) {
		FloatingMenuSection(tr("preview.menu.runtime"))
		FloatingMenuRadio(
			tr("preview.menu.p2lrt"),
			backend == PreviewBackend.P2LRT,
			{ onBackend(PreviewBackend.P2LRT) },
			enabled = P2lrtPreviewSession.runtimeAvailable,
			hint = tr(if (P2lrtPreviewSession.runtimeAvailable) "preview.menu.p2lrt.hint" else "preview.menu.p2lrt.missing"),
		)
		FloatingMenuSwitch(
			tr("preview.menu.advanced"),
			advanced,
			{ AppSettings.previewAdvanced = it },
			enabled = backend == PreviewBackend.P2LRT,
			hint = tr("preview.menu.advanced.hint"),
		)
		when {
			!cubismStatus.hostCompiled -> Unit
			cubismStatus.installed -> {
				FloatingMenuRadio(
					tr("preview.menu.cubism"),
					selected = backend == PreviewBackend.CUBISM,
					onSelect = { onBackend(PreviewBackend.CUBISM) },
					hint = tr("preview.menu.cubism.installedHint", cubismStatus.versionText ?: "5.x"),
				)
			}
			else -> {
				FloatingMenuRadio(
					tr("preview.menu.cubism"),
					selected = false,
					onSelect = {
						onDismiss()
						if (onInstallCubism != null) onInstallCubism() else onBackend(PreviewBackend.CUBISM)
					},
					hint = tr("preview.menu.cubism.installHint"),
				)
				FloatingMenuRow(
					label = tr("preview.menu.cubism.download"),
					onClick = {
						onDismiss()
						DesktopUtils.openBrowser(CubismSdkInstaller.OFFICIAL_DOWNLOAD_URL)
					},
					bar = false,
				)
			}
		}
		FloatingMenuDivider()
		FloatingMenuSection(tr("preview.menu.frameRate"))
		for (rate in AppSettings.previewFrameRates) {
			FloatingMenuRadio(
				if (rate == 0) tr("preview.menu.frameRate.display") else tr("preview.menu.frameRate.fps", rate),
				frameRate == rate,
				{ AppSettings.previewFrameRate = rate },
			)
		}
	}
}
