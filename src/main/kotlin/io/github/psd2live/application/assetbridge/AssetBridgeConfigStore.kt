package io.github.psd2live.application.assetbridge

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists

/** One saved local provider configuration profile (credentials stay strictly outside `.psd2live` projects). */
@Serializable
data class AssetBridgeProfile(
    val id: String,
    val name: String,
    val providerId: String,
    val config: JsonObject = JsonObject(emptyMap()),
    val isDefault: Boolean = false,
)

/** Top-level local profile store serialized to `~/.psd2live/asset-bridge-profiles.json`. */
@Serializable
data class AssetBridgeProfilesState(
    val version: Int = 1,
    val activeProfileId: String? = DEFAULT_BUILTIN_PROFILE_ID,
    val httpProxy: String? = null,
    val customMirrorPrefix: String? = null,
    val profiles: List<AssetBridgeProfile> = defaultProfiles(),
) {
    companion object {
        const val DEFAULT_BUILTIN_PROFILE_ID = "builtin-ncnn-default"

        fun defaultProfiles(): List<AssetBridgeProfile> = listOf(
            AssetBridgeProfile(
                id = DEFAULT_BUILTIN_PROFILE_ID,
                name = "Built-in NCNN (Local)",
                providerId = "builtin_ncnn",
                config = JsonObject(
                    mapOf(
                        "runtimeId" to JsonPrimitive("realesrgan-ncnn"),
                        "modelId" to JsonPrimitive("realesrgan-x4plus-anime"),
                        "tileSize" to JsonPrimitive(0),
                    ),
                ),
                isDefault = true,
            ),
        )
    }
}

/**
 * Local credential & provider profile store isolated in `~/.psd2live/asset-bridge-profiles.json`
 * with owner-only file permissions (`0600` on POSIX, owner-only ACL on Windows).
 *
 * Credentials stored here are NEVER serialized into `.psd2live` archives, history nodes, or logs.
 */
class AssetBridgeConfigStore(
    val filePath: Path = AssetBridgeConstants.defaultProfilesPath(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Synchronized
    fun load(): AssetBridgeProfilesState {
        if (!filePath.exists()) return AssetBridgeProfilesState()
        return try {
            val raw = Files.readString(filePath, Charsets.UTF_8)
            val parsed = json.decodeFromString<AssetBridgeProfilesState>(raw)
            if (parsed.profiles.isEmpty()) parsed.copy(profiles = AssetBridgeProfilesState.defaultProfiles()) else parsed
        } catch (_: Exception) {
            AssetBridgeProfilesState()
        }
    }

    @Synchronized
    fun save(state: AssetBridgeProfilesState) {
        val parent = filePath.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, ".profiles-", ".tmp")
        try {
            val text = json.encodeToString(AssetBridgeProfilesState.serializer(), state)
            Files.writeString(tmp, text, Charsets.UTF_8)
            applyUserOnlyPermissions(tmp)
            try {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING)
            }
            applyUserOnlyPermissions(filePath)
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    fun listProfiles(): List<AssetBridgeProfile> = load().profiles

    fun getProfile(id: String): AssetBridgeProfile? = load().profiles.firstOrNull { it.id == id }

    fun activeProfile(): AssetBridgeProfile {
        val state = load()
        return state.profiles.firstOrNull { it.id == state.activeProfileId }
            ?: state.profiles.firstOrNull { it.isDefault }
            ?: state.profiles.first()
    }

    @Synchronized
    fun upsertProfile(profile: AssetBridgeProfile): AssetBridgeProfilesState {
        val current = load()
        val updated = if (current.profiles.any { it.id == profile.id }) {
            current.profiles.map { if (it.id == profile.id) profile else it }
        } else {
            current.profiles + profile
        }
        val next = current.copy(profiles = updated)
        save(next)
        return next
    }

    @Synchronized
    fun deleteProfile(id: String): AssetBridgeProfilesState {
        val current = load()
        val remaining = current.profiles.filterNot { it.id == id }.ifEmpty { AssetBridgeProfilesState.defaultProfiles() }
        val active = if (current.activeProfileId == id) remaining.first().id else current.activeProfileId
        val next = current.copy(activeProfileId = active, profiles = remaining)
        save(next)
        return next
    }

    @Synchronized
    fun setActiveProfile(id: String): AssetBridgeProfilesState {
        val current = load()
        require(current.profiles.any { it.id == id }) { "Profile not found: $id" }
        val next = current.copy(activeProfileId = id)
        save(next)
        return next
    }

    companion object {
        /** Returns a copy of [config] with API keys, tokens, and auth headers masked for safe logging/UI display. */
        fun redactConfig(config: JsonObject): JsonObject = redactObject(config)

        private fun redactObject(obj: JsonObject): JsonObject {
            val out = LinkedHashMap<String, JsonElement>(obj.size)
            for ((k, v) in obj) {
                out[k] = when {
                    AssetBridgeSecrets.isSecretKey(k) -> JsonPrimitive("<redacted>")
                    v is JsonObject -> redactObject(v)
                    else -> v
                }
            }
            return JsonObject(out)
        }

        /** Restricts [path] to owner-only read/write permissions (POSIX `0600` or Windows owner-only ACL). */
        internal fun applyUserOnlyPermissions(path: Path) {
            val posixApplied = runCatching {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
                true
            }.getOrDefault(false)
            if (posixApplied) return

            runCatching {
                val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return@runCatching
                val owner = aclView.owner
                val entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(
                        AclEntryPermission.READ_DATA,
                        AclEntryPermission.WRITE_DATA,
                        AclEntryPermission.APPEND_DATA,
                        AclEntryPermission.READ_NAMED_ATTRS,
                        AclEntryPermission.WRITE_NAMED_ATTRS,
                        AclEntryPermission.READ_ATTRIBUTES,
                        AclEntryPermission.WRITE_ATTRIBUTES,
                        AclEntryPermission.DELETE,
                        AclEntryPermission.READ_ACL,
                        AclEntryPermission.WRITE_ACL,
                        AclEntryPermission.SYNCHRONIZE,
                    )
                    .build()
                aclView.acl = listOf(entry)
            }
        }
    }
}
