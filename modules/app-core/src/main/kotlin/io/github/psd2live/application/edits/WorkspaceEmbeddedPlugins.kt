/** Resolves, serves, and inspects embedded and external-only modifier plugins for v3 projects. */
package io.github.psd2live.application

import io.github.psd2live.core.modifier.EmbeddedPluginProvider
import io.github.psd2live.core.modifier.InstalledModifierPlugin
import io.github.psd2live.core.modifier.ModifierPluginStore
import io.github.psd2live.core.modifier.ModifierPluginZip
import io.github.psd2live.core.modifier.PluginEmbedPolicy
import io.github.psd2live.core.modifier.RigModifierStack
import io.github.psd2live.project.EmbeddedPluginDescriptor
import io.github.psd2live.project.ExternalPluginArtifactRef
import io.github.psd2live.project.PluginPackageResolver
import io.github.psd2live.project.ProjectEmbeddedPlugins
import io.github.psd2live.project.ProjectPluginEmbedPolicy
import io.github.psd2live.project.ResolvedPluginPackage
import io.github.psd2live.project.V3ArchiveSession
import io.github.psd2live.util.runQuietly
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Descriptor for an embedded plugin in an opened v3 project that has not been trusted yet. */
data class PendingUntrustedPlugin(
    val pluginId: String,
    val version: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    val shortSha256: String get() = sha256.take(12)
}

/** Collection of untrusted embedded plugins discovered when opening a v3 project. */
data class PendingUntrustedPlugins(
    val projectId: String,
    val projectFile: Path?,
    val plugins: List<PendingUntrustedPlugin>,
)

/** Status metadata for an `external-only` heavy plugin referenced by an opened v3 project. */
data class ExternalOnlyPluginStatus(
    val pluginId: String,
    val version: String,
    val sha256: String,
    val sizeBytes: Long,
    val externalArtifacts: List<ExternalPluginArtifactRef> = emptyList(),
    val installedLocally: Boolean = false,
)

data class ProjectEmbeddedPluginInspection(
    val allowedEmbeddedSha256s: Set<String>,
    val pendingUntrusted: List<PendingUntrustedPlugin>,
    val externalOnly: List<ExternalOnlyPluginStatus>,
)

/**
 * Resolves plugin references from [ModifierPluginStore] during v3 project saves.
 *
 * Lightweight plugins (`auto` <= 10 MB or `embed`) are lazily packaged into `.p2lplugin` ZIP bytes.
 * Heavy `external-only` plugins and packages exceeding [maxEmbedBytes] return declarative metadata
 * only (`packageBytes = null`), ensuring large binary blobs are never embedded in `.psd2live`.
 */
class StorePluginPackageResolver(
    private val pluginStore: ModifierPluginStore,
    private val maxEmbedBytes: Long = ProjectEmbeddedPlugins.DEFAULT_MAX_EMBED_BYTES,
) : PluginPackageResolver {
    override fun resolve(pluginReference: JsonObject): ResolvedPluginPackage? {
        val decoded = runCatching { RigModifierStack.decodePluginReference(pluginReference) }.getOrNull()
        val pluginId = decoded?.id ?: ProjectEmbeddedPlugins.extractReferenceId(pluginReference) ?: return null
        val version = decoded?.version ?: ProjectEmbeddedPlugins.extractReferenceVersion(pluginReference) ?: return null
        val sha256 = (decoded?.digest ?: ProjectEmbeddedPlugins.extractReferenceSha256(pluginReference))
            ?.lowercase()
            ?: return null
        if (pluginId.startsWith("builtin.")) return null

        val entry = decoded?.let { pluginStore.findRunnable(it) }
            ?: pluginStore.snapshot().firstOrNull {
                it.reference.id == pluginId &&
                    it.reference.version == version &&
                    it.reference.digest.equals(sha256, ignoreCase = true)
            }
            ?: return null
        if (!Files.isDirectory(entry.directory)) return null

        val totalSizeBytes = packageSizeBytes(entry)
        val projectPolicy = when (entry.manifest.embedPolicy) {
            PluginEmbedPolicy.EXTERNAL_ONLY -> ProjectPluginEmbedPolicy.EXTERNAL_ONLY
            else -> ProjectPluginEmbedPolicy.EMBED_IF_LIGHTWEIGHT
        }
        val externalArtifacts = entry.manifest.externalArtifacts.map {
            ExternalPluginArtifactRef(
                artifactId = it.artifactId,
                sha256 = it.sha256.lowercase(),
                sourceRef = it.sourceRef,
                sizeBytes = it.sizeBytes,
                kind = it.kind,
            )
        }
        val shouldEmbed = ProjectEmbeddedPlugins.shouldEmbedBlob(
            sizeBytes = totalSizeBytes,
            embedPolicy = projectPolicy,
            maxEmbedBytes = maxEmbedBytes,
        )
        return ResolvedPluginPackage(
            pluginId = entry.reference.id,
            version = entry.reference.version,
            sha256 = entry.reference.digest.lowercase(),
            sizeBytes = totalSizeBytes,
            embedPolicy = projectPolicy,
            externalArtifacts = externalArtifacts,
            packageBytes = if (shouldEmbed) {
                { packageToP2lPluginBytes(entry) }
            } else {
                null
            },
        )
    }

    private fun packageSizeBytes(entry: InstalledModifierPlugin): Long = runCatching {
        var total = Files.size(entry.directory.resolve("plugin.json"))
        for (relative in entry.manifest.files.keys) {
            total += Files.size(ModifierPluginStore.inside(entry.directory, relative))
        }
        total
    }.getOrDefault(0L)

    private fun packageToP2lPluginBytes(entry: InstalledModifierPlugin): ByteArray {
        val tempDir = Files.createTempDirectory("psd2live-embed-")
        try {
            val zipPath = tempDir.resolve("${entry.reference.digest}.zip").toAbsolutePath().normalize()
            ModifierPluginZip.write(entry, zipPath)
            return Files.readAllBytes(zipPath)
        } finally {
            runQuietly { ModifierPluginStore.deleteTree(tempDir) }
        }
    }
}

/**
 * Lazy project-scoped [EmbeddedPluginProvider] backed by a live [V3ArchiveSession].
 *
 * Only serves SHA-256 digests explicitly present in [allowed], ensuring untrusted embedded plugins
 * are never extracted or executed until the user explicitly trusts them.
 */
class ProjectScopedEmbeddedPluginProvider(
    private val sessionProvider: () -> V3ArchiveSession?,
    initialAllowedSha256s: Collection<String> = emptySet(),
) : EmbeddedPluginProvider {
    private val allowed = ConcurrentHashMap.newKeySet<String>().apply {
        initialAllowedSha256s.forEach { add(it.lowercase()) }
    }

    fun allow(sha256: String) {
        allowed.add(sha256.lowercase())
    }

    fun allowAll(sha256s: Collection<String>) {
        sha256s.forEach { allowed.add(it.lowercase()) }
    }

    override fun hasEmbeddedPlugin(sha256: String): Boolean {
        val normalized = sha256.lowercase()
        if (normalized !in allowed) return false
        if (!ProjectEmbeddedPlugins.isValidSha256(normalized)) return false
        val session = sessionProvider()?.takeIf { !it.isClosed } ?: return false
        return session.hasEntry(ProjectEmbeddedPlugins.entryPathForSha256(normalized))
    }

    override fun extractEmbeddedPlugin(sha256: String, target: Path): Boolean {
        val normalized = sha256.lowercase()
        if (normalized !in allowed) return false
        if (!ProjectEmbeddedPlugins.isValidSha256(normalized)) return false
        val session = sessionProvider()?.takeIf { !it.isClosed } ?: return false
        return session.extractEmbeddedPlugin(normalized, target)
    }
}

object WorkspaceEmbeddedPlugins {
    fun inspect(
        descriptors: List<EmbeddedPluginDescriptor>,
        pluginStore: ModifierPluginStore,
    ): ProjectEmbeddedPluginInspection {
        if (descriptors.isEmpty()) {
            return ProjectEmbeddedPluginInspection(emptySet(), emptyList(), emptyList())
        }
        val runnable = pluginStore.runnablePackages()
        fun isLocallyInstalled(desc: EmbeddedPluginDescriptor): Boolean = runnable.any {
            it.reference.id == desc.pluginId &&
                it.reference.version == desc.version &&
                it.reference.digest.equals(desc.sha256, ignoreCase = true)
        }

        val allowed = LinkedHashSet<String>()
        val untrusted = ArrayList<PendingUntrustedPlugin>()
        val externalOnly = ArrayList<ExternalOnlyPluginStatus>()

        for (desc in descriptors) {
            val normalizedSha = desc.sha256.lowercase()
            if (desc.isEmbedded) {
                val trust = pluginStore.trustRegistry.evaluateTrust(
                    pluginId = desc.pluginId,
                    version = desc.version,
                    sha256 = normalizedSha,
                    isDevLocal = false,
                )
                if (trust.allowsExecution) {
                    allowed.add(normalizedSha)
                } else if (!isLocallyInstalled(desc)) {
                    untrusted.add(
                        PendingUntrustedPlugin(
                            pluginId = desc.pluginId,
                            version = desc.version,
                            sha256 = normalizedSha,
                            sizeBytes = desc.sizeBytes,
                        )
                    )
                }
            } else if (desc.embedPolicy == ProjectPluginEmbedPolicy.EXTERNAL_ONLY.wireValue || desc.externalArtifacts.isNotEmpty()) {
                externalOnly.add(
                    ExternalOnlyPluginStatus(
                        pluginId = desc.pluginId,
                        version = desc.version,
                        sha256 = normalizedSha,
                        sizeBytes = desc.sizeBytes,
                        externalArtifacts = desc.externalArtifacts,
                        installedLocally = isLocallyInstalled(desc),
                    )
                )
            }
        }

        return ProjectEmbeddedPluginInspection(
            allowedEmbeddedSha256s = allowed,
            pendingUntrusted = untrusted,
            externalOnly = externalOnly,
        )
    }
}
