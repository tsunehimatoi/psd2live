package io.github.psd2live.core.modifier

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

enum class PluginTrustStatus {
    VERIFIED_OFFICIAL,
    VERIFIED_COMMUNITY,
    USER_TRUSTED,
    DEV_LOCAL,
    UNTRUSTED,
    ;

    val allowsExecution: Boolean
        get() = this != UNTRUSTED

    /**
     * Only registry-verified official or community plugins remain verified when exported or
     * embedded into a shared project. Local user trust and Dev Mode local-directory trust do not
     * transfer to other machines.
     */
    val isVerifiedForExport: Boolean
        get() = this == VERIFIED_OFFICIAL || this == VERIFIED_COMMUNITY
}

@Serializable
data class VerifiedPluginEntry(
    val pluginId: String,
    val version: String,
    val sha256: String,
    val publisher: String,
    val tier: String = TIER_COMMUNITY,
) {
    init {
        require(pluginId.isNotBlank() && pluginId.length <= 128 && pluginId.none(Char::isISOControl)) {
            "Invalid verified pluginId: $pluginId"
        }
        require(version.isNotBlank() && version.length <= 128 && version.none(Char::isISOControl)) {
            "Invalid verified plugin version: $version"
        }
        require(sha256.lowercase().matches(SHA256_REGEX)) {
            "Invalid verified plugin sha256: $sha256"
        }
        require(publisher.isNotBlank() && publisher.length <= 256 && publisher.none(Char::isISOControl)) {
            "Invalid verified plugin publisher: $publisher"
        }
        require(tier == TIER_OFFICIAL || tier == TIER_COMMUNITY) {
            "Unsupported verified plugin tier: $tier"
        }
    }

    fun normalized(): VerifiedPluginEntry = copy(sha256 = sha256.lowercase())

    companion object {
        const val TIER_OFFICIAL = "official"
        const val TIER_COMMUNITY = "community"
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
    }
}

@Serializable
data class VerifiedPluginManifest(
    val schemaVersion: Int = 1,
    val entries: List<VerifiedPluginEntry> = emptyList(),
)

@Serializable
data class SignedVerifiedPluginOverlay(
    val payloadJson: String,
    val signatureBase64: String,
    val keyId: String? = null,
)

@Serializable
data class UserTrustedPluginRecord(
    val sha256: String,
    val pluginId: String? = null,
    val version: String? = null,
    val trustedAtEpochMs: Long = 0L,
) {
    init {
        require(sha256.lowercase().matches(SHA256_REGEX)) {
            "Invalid trusted plugin sha256: $sha256"
        }
    }

    companion object {
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
    }
}

/**
 * Offline-first SHA-256 verified plugin registry and local user trust store.
 *
 * - Loads bundled verified entries from `plugins/verified-plugins.json` (plus runtime official
 *   built-in packages from [BundledAlgorithmArtifacts] when enabled).
 * - Supports optional Ed25519-signed incremental manifest overlays.
 * - Persists user-approved SHA-256 digests in a local JSON trust store file.
 * - Grants [PluginTrustStatus.DEV_LOCAL] to local Dev Mode directories for local execution while
 *   explicitly treating them as [PluginTrustStatus.UNTRUSTED] for shared project export.
 */
internal class PluginTrustRegistry(
    private val userTrustStorePath: Path = defaultUserTrustStorePath(),
    bundledEntries: List<VerifiedPluginEntry>? = null,
    private val includeBundledOfficialBuiltins: Boolean = true,
) {
    @Serializable
    private data class UserTrustStoreFile(
        val schemaVersion: Int = 1,
        val trusted: List<UserTrustedPluginRecord> = emptyList(),
    )

    private data class VerifiedKey(
        val pluginId: String,
        val version: String,
        val sha256: String,
    )

    companion object {
        const val BUNDLED_RESOURCE_PATH = "/plugins/verified-plugins.json"
        private val SHA256_REGEX = Regex("[a-f0-9]{64}")
        private val codec = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            prettyPrint = true
        }

        fun defaultUserTrustStorePath(): Path =
            Path.of(System.getProperty("user.home"), ".psd2live", "trusted-plugins.json")

        val shared: PluginTrustRegistry by lazy { PluginTrustRegistry() }

        fun loadBundledVerifiedEntries(
            resourcePath: String = BUNDLED_RESOURCE_PATH,
        ): List<VerifiedPluginEntry> {
            val stream = PluginTrustRegistry::class.java.getResourceAsStream(resourcePath)
                ?: return emptyList()
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = codec.decodeFromString(VerifiedPluginManifest.serializer(), text)
            require(manifest.schemaVersion == 1) {
                "Unsupported verified-plugins schemaVersion: ${manifest.schemaVersion}"
            }
            return manifest.entries.map { it.normalized() }
        }

        fun verifyEd25519Signature(
            payload: ByteArray,
            signatureBase64: String,
            publicKey: PublicKey,
        ): Boolean = runCatching {
            val sigBytes = Base64.getDecoder().decode(signatureBase64.trim())
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(publicKey)
            verifier.update(payload)
            verifier.verify(sigBytes)
        }.getOrDefault(false)

        fun verifyEd25519Signature(
            payload: ByteArray,
            signatureBase64: String,
            publicKeyX509Base64: String,
        ): Boolean = runCatching {
            val keyBytes = Base64.getDecoder().decode(publicKeyX509Base64.trim())
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(keyBytes))
            verifyEd25519Signature(payload, signatureBase64, publicKey)
        }.getOrDefault(false)
    }

    private val lock = Any()
    private val verifiedByKey = LinkedHashMap<VerifiedKey, VerifiedPluginEntry>()
    private val userTrustedBySha256 = LinkedHashMap<String, UserTrustedPluginRecord>()

    init {
        val initialEntries = bundledEntries?.map { it.normalized() } ?: loadBundledVerifiedEntries()
        for (entry in initialEntries) {
            verifiedByKey[VerifiedKey(entry.pluginId, entry.version, entry.sha256)] = entry
        }
        loadUserTrustStoreLocked()
    }

    fun verifiedEntries(): List<VerifiedPluginEntry> = synchronized(lock) {
        verifiedByKey.values.toList()
    }

    fun userTrustedRecords(): List<UserTrustedPluginRecord> = synchronized(lock) {
        userTrustedBySha256.values.sortedBy { it.sha256 }
    }

    /**
     * Verifies an Ed25519-signed incremental manifest overlay and merges its entries into the
     * in-memory verified registry. Returns `false` and makes no changes if verification fails.
     */
    fun applySignedOverlay(
        overlay: SignedVerifiedPluginOverlay,
        publicKey: PublicKey,
    ): Boolean {
        val payloadBytes = overlay.payloadJson.toByteArray(Charsets.UTF_8)
        if (!verifyEd25519Signature(payloadBytes, overlay.signatureBase64, publicKey)) {
            return false
        }
        val manifest = runCatching {
            codec.decodeFromString(VerifiedPluginManifest.serializer(), overlay.payloadJson)
        }.getOrNull() ?: return false
        if (manifest.schemaVersion != 1) return false
        val normalized = manifest.entries.map { it.normalized() }
        synchronized(lock) {
            for (entry in normalized) {
                verifiedByKey[VerifiedKey(entry.pluginId, entry.version, entry.sha256)] = entry
            }
        }
        return true
    }

    fun applySignedOverlay(
        overlay: SignedVerifiedPluginOverlay,
        publicKeyX509Base64: String,
    ): Boolean {
        val publicKey = runCatching {
            val keyBytes = Base64.getDecoder().decode(publicKeyX509Base64.trim())
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(keyBytes))
        }.getOrNull() ?: return false
        return applySignedOverlay(overlay, publicKey)
    }

    fun evaluateTrust(
        pluginId: String,
        version: String,
        sha256: String,
        isDevLocal: Boolean = false,
    ): PluginTrustStatus {
        val normalizedSha = sha256.lowercase()
        if (!normalizedSha.matches(SHA256_REGEX)) {
            return PluginTrustStatus.UNTRUSTED
        }
        synchronized(lock) {
            val verified = verifiedByKey[VerifiedKey(pluginId, version, normalizedSha)]
            if (verified != null) {
                return if (verified.tier == VerifiedPluginEntry.TIER_OFFICIAL) {
                    PluginTrustStatus.VERIFIED_OFFICIAL
                } else {
                    PluginTrustStatus.VERIFIED_COMMUNITY
                }
            }
            if (includeBundledOfficialBuiltins && isBundledOfficialBuiltin(pluginId, version, normalizedSha)) {
                return PluginTrustStatus.VERIFIED_OFFICIAL
            }
            if (normalizedSha in userTrustedBySha256) {
                return PluginTrustStatus.USER_TRUSTED
            }
            if (isDevLocal) {
                return PluginTrustStatus.DEV_LOCAL
            }
            return PluginTrustStatus.UNTRUSTED
        }
    }

    /**
     * Evaluates trust when exporting or embedding a plugin into a shared project.
     * Local Dev Mode trust and machine-local user trust never transfer across machines.
     */
    fun evaluateExportTrust(
        pluginId: String,
        version: String,
        sha256: String,
    ): PluginTrustStatus {
        val status = evaluateTrust(pluginId, version, sha256, isDevLocal = false)
        return if (status.isVerifiedForExport) status else PluginTrustStatus.UNTRUSTED
    }

    fun trustBySha256(
        sha256: String,
        pluginId: String? = null,
        version: String? = null,
        trustedAtEpochMs: Long = System.currentTimeMillis(),
    ): UserTrustedPluginRecord {
        val normalizedSha = sha256.lowercase()
        require(normalizedSha.matches(SHA256_REGEX)) { "Invalid plugin sha256: $sha256" }
        val record = UserTrustedPluginRecord(
            sha256 = normalizedSha,
            pluginId = pluginId,
            version = version,
            trustedAtEpochMs = trustedAtEpochMs,
        )
        synchronized(lock) {
            userTrustedBySha256[normalizedSha] = record
            saveUserTrustStoreLocked()
        }
        return record
    }

    fun revokeTrust(sha256: String): Boolean {
        val normalizedSha = sha256.lowercase()
        synchronized(lock) {
            val removed = userTrustedBySha256.remove(normalizedSha) ?: return false
            saveUserTrustStoreLocked()
            return removed.sha256 == normalizedSha
        }
    }

    fun reloadUserTrustStore() {
        synchronized(lock) {
            userTrustedBySha256.clear()
            loadUserTrustStoreLocked()
        }
    }

    private fun isBundledOfficialBuiltin(pluginId: String, version: String, normalizedSha: String): Boolean {
        if (!pluginId.startsWith("builtin.")) return false
        return runCatching {
            BundledAlgorithmArtifacts.artifacts.any { artifact ->
                artifact.reference.id == pluginId &&
                    artifact.reference.version == version &&
                    artifact.reference.digest.equals(normalizedSha, ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    private fun loadUserTrustStoreLocked() {
        if (!Files.isRegularFile(userTrustStorePath, NOFOLLOW_LINKS)) return
        runCatching {
            val parsed = codec.decodeFromString(
                UserTrustStoreFile.serializer(),
                Files.readString(userTrustStorePath, Charsets.UTF_8),
            )
            if (parsed.schemaVersion != 1) return@runCatching
            for (record in parsed.trusted) {
                val normalized = record.copy(sha256 = record.sha256.lowercase())
                userTrustedBySha256[normalized.sha256] = normalized
            }
        }
    }

    private fun saveUserTrustStoreLocked() {
        val parent = userTrustStorePath.parent
        if (parent != null) Files.createDirectories(parent)
        val payload = codec.encodeToString(
            UserTrustStoreFile.serializer(),
            UserTrustStoreFile(
                schemaVersion = 1,
                trusted = userTrustedBySha256.values.sortedBy { it.sha256 },
            ),
        )
        val temp = Files.createTempFile(parent ?: Path.of("."), ".trusted-plugins-", ".tmp")
        try {
            Files.writeString(temp, payload, Charsets.UTF_8)
            try {
                Files.move(temp, userTrustStorePath, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, userTrustStorePath, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
