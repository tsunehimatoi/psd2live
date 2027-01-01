/** UI state models for untrusted embedded plugin approval prompts and external-only plugin hints. */
package io.github.psd2live.ui.state

import io.github.psd2live.application.ExternalOnlyPluginStatus
import io.github.psd2live.application.PendingUntrustedPlugin
import io.github.psd2live.application.PendingUntrustedPlugins

/** UI representation of one untrusted embedded plugin awaiting user approval. */
data class UntrustedPluginPromptItem(
    val pluginId: String,
    val version: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    val shortSha256: String get() = sha256.take(12)
    val identity: String get() = "$pluginId@$version"

    internal companion object {
        fun from(plugin: PendingUntrustedPlugin): UntrustedPluginPromptItem = UntrustedPluginPromptItem(
            pluginId = plugin.pluginId,
            version = plugin.version,
            sha256 = plugin.sha256,
            sizeBytes = plugin.sizeBytes,
        )
    }
}

/** Open-time modal prompt state shown when an opened v3 project contains untrusted embedded plugins. */
data class UntrustedPluginPromptState(
    val projectId: String,
    val plugins: List<UntrustedPluginPromptItem>,
    val inProgress: Boolean = false,
    val errorMessage: String? = null,
) {
    internal companion object {
        fun from(pending: PendingUntrustedPlugins): UntrustedPluginPromptState = UntrustedPluginPromptState(
            projectId = pending.projectId,
            plugins = pending.plugins.map(UntrustedPluginPromptItem::from),
        )
    }
}

/** Lightweight non-blocking hint metadata for an `external-only` heavy plugin referenced by the project. */
data class ExternalOnlyPluginHint(
    val pluginId: String,
    val version: String,
    val sha256: String,
    val sizeBytes: Long,
    val externalArtifactIds: List<String> = emptyList(),
    val installedLocally: Boolean = false,
) {
    internal companion object {
        fun from(status: ExternalOnlyPluginStatus): ExternalOnlyPluginHint = ExternalOnlyPluginHint(
            pluginId = status.pluginId,
            version = status.version,
            sha256 = status.sha256,
            sizeBytes = status.sizeBytes,
            externalArtifactIds = status.externalArtifacts.map { it.artifactId },
            installedLocally = status.installedLocally,
        )
    }
}
