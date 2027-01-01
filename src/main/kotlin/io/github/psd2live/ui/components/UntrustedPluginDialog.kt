/**
 * Confirmation modal shown when opening a v3 project containing untrusted embedded plugins,
 * allowing users to stay materialized-only or trust the listed SHA-256 digests.
 */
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.psd2live.i18n.tr
import io.github.psd2live.ui.state.UntrustedPluginPromptState
import io.github.psd2live.ui.theme.Corners
import io.github.psd2live.ui.theme.LocalToolColors
import io.github.psd2live.ui.theme.LocalToolTypography
import io.github.psd2live.ui.theme.Spacing
import java.util.Locale

/**
 * Confirmation dialog shown when opening a v3 project containing untrusted embedded plugins.
 *
 * The project is already safely open in materialized mode with zero plugin code executed.
 * The user can keep the project materialized-only or trust the listed plugins by SHA-256.
 */
@Composable
internal fun UntrustedPluginDialog(
    prompt: UntrustedPluginPromptState,
    onKeepMaterialized: () -> Unit,
    onTrustAndEnable: () -> Unit,
) {
    val colors = LocalToolColors.current
    val typography = LocalToolTypography.current

    ModalDialogFrame(
        title = tr("plugin.trust.dialog.title"),
        subtitle = tr("plugin.trust.dialog.subtitle", prompt.plugins.size),
        onDismiss = onKeepMaterialized,
        dismissible = !prompt.inProgress,
        tone = ModalTone.WARNING,
        width = 500.dp,
        bodySpacing = 12.dp,
        onConfirm = {
            if (!prompt.inProgress) onTrustAndEnable()
        },
        footer = {
            CompactButton(
                text = tr("plugin.trust.dialog.keepMaterialized"),
                onClick = onKeepMaterialized,
                enabled = !prompt.inProgress,
            )
            CompactButton(
                text = tr("plugin.trust.dialog.trustAndEnable"),
                onClick = onTrustAndEnable,
                enabled = !prompt.inProgress,
                isPrimary = true,
            )
        },
    ) {
        ModalMessage(tr("plugin.trust.dialog.description"))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.inputBackground, RoundedCornerShape(Corners.Control))
                .border(BorderStroke(1.dp, colors.divider), RoundedCornerShape(Corners.Control))
                .padding(Spacing.Margin),
            verticalArrangement = Arrangement.spacedBy(Spacing.Gap),
        ) {
            Text(
                text = tr("plugin.trust.dialog.listHeader"),
                style = typography.caption.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                color = colors.textMuted,
            )

            prompt.plugins.forEachIndexed { index, plugin ->
                if (index > 0) {
                    Divider(color = colors.divider, thickness = 1.dp)
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = plugin.identity,
                            style = typography.body.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = Spacing.Gap),
                        )
                        Text(
                            text = formatPluginSize(plugin.sizeBytes),
                            style = typography.monoSmall,
                            color = colors.textMuted,
                        )
                    }
                    Text(
                        text = tr("plugin.trust.dialog.sha256", plugin.shortSha256),
                        style = typography.monoSmall,
                        color = colors.textMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (prompt.inProgress) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = tr("plugin.trust.dialog.enabling"),
                    style = typography.caption.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = colors.accent,
                    backgroundColor = colors.controlBackground,
                )
            }
        }

        prompt.errorMessage?.takeIf { it.isNotBlank() }?.let { error ->
            Text(
                text = tr("plugin.trust.dialog.failed", error),
                style = typography.caption.copy(fontSize = 11.sp, lineHeight = 15.sp),
                color = colors.error,
            )
        }
    }
}

private fun formatPluginSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    return when {
        bytes >= mb -> String.format(Locale.US, "%.2f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
